/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.AtomixCluster;
import io.camunda.application.commons.actor.ActorClockConfiguration;
import io.camunda.application.commons.actor.ActorIdleStrategyConfiguration.IdleStrategySupplier;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration;
import io.camunda.application.commons.actor.GatewayActorScheduler;
import io.camunda.application.commons.broker.client.BrokerClientConfiguration;
import io.camunda.application.commons.clustering.AtomixClusterConfiguration;
import io.camunda.application.commons.clustering.DynamicClusterServices;
import io.camunda.application.commons.configuration.GatewayBasedConfiguration;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beans.GatewayBasedProperties;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.gateway.impl.SpringGatewayBridge;
import io.camunda.zeebe.gateway.impl.configuration.ClusterCfg;
import io.camunda.zeebe.gateway.impl.configuration.NetworkCfg;
import io.camunda.zeebe.gateway.impl.configuration.SecurityCfg;
import io.camunda.zeebe.gateway.impl.stream.JobStreamClient;
import io.camunda.zeebe.gateway.rest.config.GatewayRestConfiguration;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.test.util.asserts.SslAssert;
import io.camunda.zeebe.test.util.socket.SocketUtil;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.Certificate;
import org.agrona.CloseHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.mock.env.MockEnvironment;

final class StandaloneGatewaySecurityTest {
  private SelfSignedCertificate certificate;
  private Gateway gateway;
  private BrokerClient brokerClient;
  private AtomixCluster atomixCluster;
  private ActorScheduler actorScheduler;
  private JobStreamClient jobStreamClient;
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  @BeforeEach
  void beforeEach() throws Exception {
    certificate = new SelfSignedCertificate();
  }

  @AfterEach
  public void tearDown() {
    CloseHelper.quietCloseAll(
        gateway, brokerClient, jobStreamClient, actorScheduler, () -> atomixCluster.stop().join());
  }

  @Test
  void shouldFailToStartWhenClusterPortIsAlreadyInUse() throws IOException {
    // given
    final var clusterAddress = SocketUtil.getNextAddress();

    // bind the cluster port before the gateway tries to use it
    try (final var serverSocket = new ServerSocket()) {
      serverSocket.setReuseAddress(true);
      serverSocket.bind(
          new InetSocketAddress(clusterAddress.getHostName(), clusterAddress.getPort()));

      final var cfg = createGatewayCfg(clusterAddress);

      // when - then
      assertThatThrownBy(() -> gateway = buildGateway(cfg))
          .satisfies(
              throwable -> {
                final var rootCause = throwable.getCause();
                assertThat(rootCause)
                    .isNotNull()
                    .matches(
                        cause ->
                            cause instanceof BindException
                                || cause
                                    .getClass()
                                    .getName()
                                    .equals("io.netty.channel.unix.Errors$NativeIoException"),
                        "is a bind-related exception")
                    .hasMessageContaining("Address already in use");
              });
    }
  }

  @Test
  void shouldFailToStartWhenGatewayPortIsAlreadyInUse() throws IOException {
    // given
    final var cfg = createGatewayCfg();
    final var gatewayPort = cfg.getNetwork();

    // bind the gateway port after the cluster started, so that only the gateway start fails
    try (final var serverSocket = new ServerSocket()) {
      serverSocket.setReuseAddress(true);
      serverSocket.bind(new InetSocketAddress(gatewayPort.getHost(), gatewayPort.getPort()));

      // when - then
      assertThatThrownBy(() -> gateway = buildGateway(cfg))
          .hasStackTraceContaining("Failed to bind to address")
          .hasStackTraceContaining("Address already in use");
    }
  }

  @Test
  void shouldCloseGatewayWhenItFailsToStart() {
    // given
    final var cfg = createGatewayCfg();

    try (final var constructed =
        Mockito.mockConstruction(
            Gateway.class,
            (mock, context) ->
                Mockito.when(mock.start())
                    .thenReturn(
                        CompletableActorFuture.completedExceptionally(
                            new IllegalStateException("start failed"))))) {

      // when - then
      assertThatThrownBy(() -> buildGateway(cfg)).hasStackTraceContaining("start failed");
      assertThat(constructed.constructed()).hasSize(1);
      Mockito.verify(constructed.constructed().getFirst()).close();
    }
  }

  @Test
  void shouldStartWithTlsEnabled() throws Exception {
    // given
    final var cfg = createGatewayCfg();

    // when
    gateway = buildGateway(cfg);

    // then
    final var clusterAddress =
        new InetSocketAddress(cfg.getCluster().getHost(), cfg.getCluster().getPort());
    SslAssert.assertThat(clusterAddress).isSecuredBy(certificate);
  }

  @Test
  void shouldStartWithTlsEnabledWithPasswordProtectedKeyStoreFile() {
    // given
    final var cfg = createGatewayCfg();
    final var pkcs12 = createPKCS12File();
    cfg.getSecurity()
        .setEnabled(true)
        .setCertificateChainPath(null)
        .setPrivateKeyPath(null)
        .getKeyStore()
        .setFilePath(pkcs12)
        .setPassword("password");

    // when
    gateway = buildGateway(cfg);

    // then
    final var clusterAddress =
        new InetSocketAddress(cfg.getCluster().getHost(), cfg.getCluster().getPort());
    SslAssert.assertThat(clusterAddress).isSecuredBy(certificate);
  }

  @Test
  void shouldNotStartWithTlsEnabledAndWrongCert() {
    // given
    final var cfg = createGatewayCfg();
    cfg.getCluster().getSecurity().setCertificateChainPath(new File("/tmp/i-dont-exist.crt"));

    // when - then
    assertThatCode(() -> buildGateway(cfg))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected the node's inter-cluster communication certificate to be at /tmp/i-dont-exist.crt, but either the file is missing or it is not readable");
  }

  @Test
  void shouldNotStartWithTlsEnabledAndWrongKey() {
    // given
    final var cfg = createGatewayCfg();
    cfg.getCluster().getSecurity().setPrivateKeyPath(new File("/tmp/i-dont-exist.key"));

    // when - then
    assertThatCode(() -> buildGateway(cfg))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected the node's inter-cluster communication private key to be at /tmp/i-dont-exist.key, but either the file is missing or it is not readable");
  }

  @Test
  void shouldNotStartWithTlsEnabledAndNoPrivateKey() {
    // given
    final var cfg = createGatewayCfg();
    cfg.getCluster().getSecurity().setPrivateKeyPath(null);

    // when - then
    assertThatCode(() -> buildGateway(cfg))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected a private key in order to enable inter-cluster communication security, but none given");
  }

  @Test
  void shouldNotStartWithTlsEnabledAndNoCert() {
    // given
    final var cfg = createGatewayCfg();
    cfg.getCluster().getSecurity().setCertificateChainPath(null);

    // when - then
    assertThatCode(() -> buildGateway(cfg))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected a certificate chain in order to enable inter-cluster communication security, but none given");
  }

  private File createPKCS12File() {
    try {
      final var store = KeyStore.getInstance("PKCS12");
      final var chain = new Certificate[] {certificate.cert()};
      final var file = Files.createTempFile("id", ".p12").toFile();

      store.load(null, null);
      store.setKeyEntry("key", certificate.key(), "password".toCharArray(), chain);

      try (final var fOut = new FileOutputStream(file)) {
        store.store(fOut, "password".toCharArray());
      }

      return file;
    } catch (final Exception e) {
      throw new RuntimeException("Failed to create PKCS12 file", e);
    }
  }

  private GatewayBasedProperties createGatewayCfg() {
    final var gatewayAddress = SocketUtil.getNextAddress();
    final var clusterAddress = SocketUtil.getNextAddress();
    final var config = new GatewayBasedProperties();
    config.setNetwork(
        new NetworkCfg().setHost(gatewayAddress.getHostName()).setPort(gatewayAddress.getPort()));
    config.setCluster(
        new ClusterCfg()
            .setHost(clusterAddress.getHostName())
            .setPort(clusterAddress.getPort())
            .setSecurity(
                new SecurityCfg()
                    .setEnabled(true)
                    .setCertificateChainPath(certificate.certificate())
                    .setPrivateKeyPath(certificate.privateKey())));
    return config;
  }

  private GatewayBasedProperties createGatewayCfg(final InetSocketAddress clusterAddress) {
    final var gatewayAddress = SocketUtil.getNextAddress();
    final var config = new GatewayBasedProperties();
    config.setNetwork(
        new NetworkCfg().setHost(gatewayAddress.getHostName()).setPort(gatewayAddress.getPort()));
    config.setCluster(
        new ClusterCfg().setHost(clusterAddress.getHostName()).setPort(clusterAddress.getPort()));
    return config;
  }

  private Gateway buildGateway(final GatewayBasedProperties gatewayCfg) {
    final var gatewayConfig = new GatewayBasedConfiguration(gatewayCfg, new LifecycleProperties());
    final var schedulerConfig = gatewayConfig.schedulerConfiguration();
    final var brokerClientConfig = gatewayConfig.brokerClientConfig();

    final var clusterConfig = gatewayConfig.clusterConfig();
    final var clusterConfiguration =
        new AtomixClusterConfiguration(
            clusterConfig,
            gatewayConfig.schedulerIdentity(),
            meterRegistry,
            gatewayConfig.memberType());
    atomixCluster = clusterConfiguration.clusterAndGossiper().cluster();
    final var actorSchedulerConfiguration =
        new ActorSchedulerConfiguration(
            schedulerConfig,
            IdleStrategySupplier.ofDefault(),
            new ActorClockConfiguration(false),
            meterRegistry);

    actorScheduler = actorSchedulerConfiguration.scheduler();
    final var topologyServices =
        new DynamicClusterServices(actorScheduler, atomixCluster, meterRegistry);
    final var gatewayClusterConfigurationService =
        topologyServices.gatewayClusterTopologyService(
            gatewayCfg.getCluster().getConfigManager().gossip());

    final var brokerClientConfiguration =
        new BrokerClientConfiguration(
            brokerClientConfig,
            atomixCluster,
            GatewayActorScheduler.shared(actorScheduler),
            meterRegistry);
    final var topologyManager =
        brokerClientConfiguration.brokerTopologyManager(gatewayClusterConfigurationService);
    brokerClient = brokerClientConfiguration.brokerClient(topologyManager);
    jobStreamClient =
        new JobStreamComponent()
            .jobStreamClient(
                GatewayActorScheduler.shared(actorScheduler), atomixCluster, meterRegistry);
    final var gatewayRestConfiguration = new GatewayRestConfiguration();
    gatewayRestConfiguration.setMaxNameFieldLength(32 * 1024);

    // this test exercises only TLS startup, so run with an unprotected API to avoid wiring real
    // per-tenant authentication factories
    final var camunda = new Camunda();
    camunda.getSecurity().getAuthentication().setUnprotectedApi(true);

    return new GatewayModuleConfiguration()
        .gateway(
            gatewayConfig,
            PhysicalTenantResolver.of(new MockEnvironment(), camunda),
            new SpringGatewayBridge(),
            GatewayActorScheduler.shared(actorScheduler),
            atomixCluster,
            brokerClient,
            jobStreamClient,
            null,
            null,
            null,
            null,
            new SimpleMeterRegistry(),
            gatewayRestConfiguration,
            camunda,
            null);
  }
}
