/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.configuration;

import io.atomix.cluster.ClusterConfig;
import io.atomix.cluster.MemberConfig;
import io.atomix.cluster.discovery.DynamicDiscoveryConfig;
import io.atomix.cluster.messaging.MessagingConfig;
import io.atomix.cluster.protocol.SwimMembershipProtocolConfig;
import io.atomix.utils.net.Address;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration.SchedulerConfiguration;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration.SchedulerIdentity;
import io.camunda.application.commons.broker.client.BrokerClientConfiguration.BrokerClientCfg;
import io.camunda.application.commons.condition.ConditionalOnAnyHttpGatewayEnabled;
import io.camunda.application.commons.job.HttpJobHandlerConfiguration.ActivateJobHandlerConfiguration;
import io.camunda.configuration.beans.GatewayBasedProperties;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.gateway.RestApiCompositeFilter;
import io.camunda.zeebe.gateway.impl.configuration.ClusterCfg;
import io.camunda.zeebe.gateway.impl.configuration.FilterCfg;
import io.camunda.zeebe.gateway.impl.configuration.GatewayCfg;
import io.camunda.zeebe.gateway.impl.configuration.MembershipCfg;
import io.camunda.zeebe.gateway.rest.impl.filters.FilterRepository;
import jakarta.servlet.Filter;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("!broker")
@NullMarked
public final class GatewayBasedConfiguration {

  private final GatewayBasedProperties properties;
  private final LifecycleProperties lifecycleProperties;

  @Autowired
  public GatewayBasedConfiguration(
      final GatewayBasedProperties properties, final LifecycleProperties lifecycleProperties) {
    this.properties = properties;
    this.lifecycleProperties = lifecycleProperties;
    properties.init();
  }

  public GatewayBasedProperties config() {
    return properties;
  }

  public Duration shutdownTimeout() {
    return lifecycleProperties.getTimeoutPerShutdownPhase();
  }

  /**
   * Registers the user-defined REST API filters configured under {@code zeebe.gateway.filters}.
   *
   * <p>Returned as a {@link FilterRegistrationBean} rather than a bare {@link
   * org.springframework.web.filter.CompositeFilter} bean so the registration can be switched off.
   * Spring Boot maps every {@link Filter}-typed bean onto {@code /*}, and configuring no filters is
   * the common case, so the registration is disabled unless at least one filter was loaded.
   *
   * <p>An empty composite filter is not inert, so this is a behaviour change for deployments with
   * no filters configured. {@link RestApiCompositeFilter} wraps the rest of the chain in a {@code
   * catch (Exception)} that renders a {@code 500} {@code application/problem+json} body titled
   * "Filter issue"; with an empty filter list {@code CompositeFilter} invokes the original chain
   * directly, so that catch-all still applied to everything downstream — including the {@code
   * DispatcherServlet}, since the registration has the lowest precedence and is therefore the
   * innermost filter. Once the registration is disabled those exceptions take the container's error
   * dispatch to {@code /error}, where {@code GlobalErrorController} answers with the same status
   * and content type and the title "Internal Server Error". {@code /error} is listed in {@code
   * SecurityPaths.UNPROTECTED_PATHS}, so the re-entry into the security chains on the error
   * dispatch is served by the unprotected chain and an anonymous request still sees the 500.
   */
  @ConditionalOnAnyHttpGatewayEnabled
  @Bean
  public FilterRegistrationBean<RestApiCompositeFilter> restApiCompositeFilter() {
    final List<FilterCfg> filterCfgs = properties.getFilters();
    final List<Filter> filters = new FilterRepository().load(filterCfgs).instantiate().toList();

    final var registration = new FilterRegistrationBean<>(new RestApiCompositeFilter(filters));
    registration.setEnabled(!filters.isEmpty());
    return registration;
  }

  @Bean
  public ActivateJobHandlerConfiguration activateJobHandlerConfiguration() {
    return new ActivateJobHandlerConfiguration(
        "ActivateJobsHandlerRest-Gateway",
        properties.getLongPolling(),
        properties.getNetwork().getMaxMessageSize());
  }

  @Bean
  public BrokerClientCfg brokerClientConfig() {
    return new BrokerClientCfg(properties.getCluster().getRequestTimeout());
  }

  @Bean
  public MemberType memberType() {
    return MemberType.GATEWAY;
  }

  @Bean
  public SchedulerIdentity schedulerIdentity() {
    return new SchedulerIdentity("Gateway", properties.getCluster().getMemberId());
  }

  @Bean
  public SchedulerConfiguration schedulerConfiguration() {
    final var cpuThreads = properties.getThreads().getManagementThreads();
    // We set ioThreads to zero as the Gateway isn't using any IO threads.
    final var ioThreads = 0;
    final var metricsEnabled = false;
    final var identity = schedulerIdentity();
    // the gateway is the only component of the process, so it needs no separate scheduler
    final var gatewayCpuThreads = 0;
    return new SchedulerConfiguration(
        cpuThreads,
        ioThreads,
        gatewayCpuThreads,
        metricsEnabled,
        identity.prefix(),
        identity.nodeId(),
        false);
  }

  @Bean
  public ClusterConfig clusterConfig() {
    final var cluster = properties.getCluster();
    final var name = cluster.getClusterName();
    final var messaging = messagingConfig(properties);
    final var discovery = discoveryConfig(cluster.getInitialContactPoints());
    final var membership = membershipConfig(cluster.getMembership());
    final var member = memberConfig(cluster);

    return new ClusterConfig()
        .setClusterId(name)
        .setNodeConfig(member)
        .setDiscoveryConfig(discovery)
        .setMessagingConfig(messaging)
        .setProtocolConfig(membership);
  }

  private MemberConfig memberConfig(final ClusterCfg cluster) {
    final var advertisedAddress =
        Address.from(cluster.getAdvertisedHost(), cluster.getAdvertisedPort());

    return new MemberConfig().setId(cluster.getMemberId()).setAddress(advertisedAddress);
  }

  private SwimMembershipProtocolConfig membershipConfig(final MembershipCfg config) {
    return new SwimMembershipProtocolConfig()
        .setBroadcastDisputes(config.isBroadcastDisputes())
        .setBroadcastUpdates(config.isBroadcastUpdates())
        .setFailureTimeout(config.getFailureTimeout())
        .setGossipFanout(config.getGossipFanout())
        .setGossipInterval(config.getGossipInterval())
        .setNotifySuspect(config.isNotifySuspect())
        .setProbeInterval(config.getProbeInterval())
        .setProbeTimeout(config.getProbeTimeout())
        .setSuspectProbes(config.getSuspectProbes())
        .setSyncInterval(config.getSyncInterval());
  }

  private DynamicDiscoveryConfig discoveryConfig(final Collection<String> contactPoints) {
    return new DynamicDiscoveryConfig().setAddresses(contactPoints);
  }

  private MessagingConfig messagingConfig(final GatewayCfg config) {
    final var cluster = config.getCluster();

    final var messaging =
        new MessagingConfig()
            .setCompressionAlgorithm(cluster.getMessageCompression())
            .setInterfaces(Collections.singletonList(cluster.getHost()))
            .setPort(cluster.getPort());
    if (cluster.getSocketSendBuffer() != null) {
      messaging.setSocketSendBuffer((int) cluster.getSocketSendBuffer().toBytes());
    }
    if (cluster.getSocketReceiveBuffer() != null) {
      messaging.setSocketReceiveBuffer((int) cluster.getSocketReceiveBuffer().toBytes());
    }

    final var security = cluster.getSecurity();
    if (security.isEnabled()) {
      messaging
          .setTlsEnabled(true)
          .configureTls(
              security.getKeyStore().getFilePath(),
              security.getKeyStore().getPassword(),
              security.getPrivateKeyPath(),
              security.getCertificateChainPath());
    }
    return messaging;
  }
}
