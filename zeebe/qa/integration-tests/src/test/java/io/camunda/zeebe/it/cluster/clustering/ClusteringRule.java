/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static io.camunda.zeebe.broker.Broker.LOG;
import static io.camunda.zeebe.broker.test.EmbeddedBrokerConfigurator.DEBUG_EXPORTER;
import static io.camunda.zeebe.broker.test.EmbeddedBrokerConfigurator.TEST_RECORDER;
import static io.camunda.zeebe.broker.test.EmbeddedBrokerConfigurator.setCluster;
import static io.camunda.zeebe.broker.test.EmbeddedBrokerConfigurator.setInitialContactPoints;
import static io.camunda.zeebe.broker.test.EmbeddedBrokerRule.assignSocketAddresses;
import static io.camunda.zeebe.protocol.Protocol.START_PARTITION_ID;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.messaging.impl.NettyMessagingService;
import io.atomix.cluster.messaging.impl.NettyUnicastService;
import io.atomix.utils.Version;
import io.camunda.application.commons.actor.ActorClockConfiguration;
import io.camunda.application.commons.actor.ActorIdleStrategyConfiguration.IdleStrategySupplier;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration;
import io.camunda.application.commons.actor.GatewayActorScheduler;
import io.camunda.application.commons.broker.client.BrokerClientConfiguration;
import io.camunda.application.commons.clustering.AtomixClusterConfiguration;
import io.camunda.application.commons.clustering.DynamicClusterServices;
import io.camunda.application.commons.configuration.BrokerBasedConfiguration;
import io.camunda.application.commons.configuration.GatewayBasedConfiguration;
import io.camunda.application.commons.configuration.WorkingDirectoryConfiguration;
import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.api.response.BrokerInfo;
import io.camunda.client.api.response.Topology;
import io.camunda.client.impl.util.AddressUtil;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.configuration.beans.GatewayBasedProperties;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.PartitionListener;
import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.bootstrap.BrokerContext;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirectorContext;
import io.camunda.zeebe.broker.partitioning.PartitionManagerImpl;
import io.camunda.zeebe.broker.system.SystemContext;
import io.camunda.zeebe.broker.system.SystemContextTestFactory;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ConfigManagerCfg;
import io.camunda.zeebe.broker.system.configuration.RocksdbCfg;
import io.camunda.zeebe.broker.system.management.BrokerAdminService;
import io.camunda.zeebe.broker.system.management.PartitionStatus;
import io.camunda.zeebe.broker.test.TestClusterFactory;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration.MemoryAllocationStrategy;
import io.camunda.zeebe.dynamic.config.GatewayClusterConfigurationService;
import io.camunda.zeebe.dynamic.config.gossip.ClusterConfigurationGossiperConfig;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.engine.state.QueryService;
import io.camunda.zeebe.gateway.Gateway;
import io.camunda.zeebe.gateway.JobStreamComponent;
import io.camunda.zeebe.gateway.api.util.GatewayTestFactory;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerCreateProcessInstanceRequest;
import io.camunda.zeebe.gateway.impl.configuration.GatewayCfg;
import io.camunda.zeebe.gateway.impl.stream.JobStreamClient;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.qa.util.cluster.TestMembership;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.shared.management.ActorClockService.MutableClock;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import io.camunda.zeebe.test.util.asserts.TopologyAssert;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import io.camunda.zeebe.test.util.socket.SocketUtil;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.exception.UncheckedExecutionException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.util.NetUtil;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.agrona.CloseHelper;
import org.agrona.LangUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.assertj.core.api.Assertions;
import org.awaitility.Awaitility;
import org.junit.rules.ExternalResource;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.util.unit.DataSize;

/**
 * @deprecated Do not use this class in new tests. It is a JUnit 4 {@link
 *     org.junit.rules.ExternalResource} that wires up an embedded cluster manually, which is
 *     fragile and hard to maintain. New tests should use the {@code @ZeebeIntegration} JUnit 5
 *     extension together with {@link io.camunda.zeebe.qa.util.cluster.TestCluster}, which provides
 *     the same multi-broker/multi-partition capabilities with a cleaner lifecycle and better
 *     isolation.
 */
@Deprecated
public class ClusteringRule extends ExternalResource {
  private static final Logger LOGGER = LoggerFactory.getLogger(ClusteringRule.class);
  private static final AtomicLong CLUSTER_COUNT = new AtomicLong(0);
  private static final boolean ENABLE_DEBUG_EXPORTER = false;
  private static final String RAFT_PARTITION_PATH =
      PartitionManagerImpl.DEFAULT_GROUP_NAME + "/partitions/1";

  private final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();
  private final ArrayDeque<AutoCloseable> closeables = new ArrayDeque<>();
  private final TemporaryFolder temporaryFolder = new TemporaryFolder();

  // configuration
  private final int partitionCount;
  private final int replicationFactor;
  private final int clusterSize;
  private final Consumer<BrokerCfg> brokerConfigurator;
  private final Consumer<GatewayCfg> gatewayConfigurator;
  private final Consumer<CamundaClientBuilder> clientConfigurator;
  private final Map<Integer, Broker> brokers;
  private final Map<Integer, BrokerBasedProperties> brokerCfgs;
  private final List<Integer> partitionIds;
  private final String clusterName;
  private final Map<Integer, LogStream> logstreams;

  // cluster
  private CamundaClient client;
  private GatewayResource gatewayResource;
  private CountDownLatch partitionLatch;
  private final Map<Integer, Leader> partitionLeader;
  private final Map<Integer, SpringBrokerBridge> springBrokerBridge;
  private final Map<Integer, SystemContext> systemContexts;
  private final Map<Integer, ClusterGossiper> clusterGossipers;
  private final ActorClockConfiguration actorClockConfiguration;
  private List<InetSocketAddress> internalApiAddresses;

  public ClusteringRule() {
    this(3);
  }

  public ClusteringRule(final int clusterSize) {
    this(clusterSize, clusterSize, clusterSize);
  }

  public ClusteringRule(
      final int partitionCount, final int replicationFactor, final int clusterSize) {
    this(partitionCount, replicationFactor, clusterSize, cfg -> {});
  }

  public ClusteringRule(
      final int partitionCount,
      final int replicationFactor,
      final int clusterSize,
      final Consumer<BrokerCfg> configurator) {
    this(
        partitionCount,
        replicationFactor,
        clusterSize,
        configurator,
        gatewayCfg -> {},
        builder -> {});
  }

  public ClusteringRule(
      final int partitionCount,
      final int replicationFactor,
      final int clusterSize,
      final Consumer<BrokerCfg> brokerConfigurator,
      final Consumer<GatewayCfg> gatewayConfigurator) {
    this(
        partitionCount,
        replicationFactor,
        clusterSize,
        brokerConfigurator,
        gatewayConfigurator,
        builder -> {});
  }

  public ClusteringRule(
      final int partitionCount,
      final int replicationFactor,
      final int clusterSize,
      final Consumer<BrokerCfg> brokerConfigurator,
      final Consumer<GatewayCfg> gatewayConfigurator,
      final Consumer<CamundaClientBuilder> clientConfigurator) {
    this.partitionCount = partitionCount;
    this.replicationFactor = replicationFactor;
    this.clusterSize = clusterSize;
    this.brokerConfigurator = brokerConfigurator;
    this.gatewayConfigurator = gatewayConfigurator;
    this.clientConfigurator = clientConfigurator;

    actorClockConfiguration = new ActorClockConfiguration(true);
    brokers = new HashMap<>();
    brokerCfgs = new HashMap<>();
    systemContexts = new HashMap<>();
    clusterGossipers = new HashMap<>();
    partitionLeader = new ConcurrentHashMap<>();
    logstreams = new ConcurrentHashMap<>();
    springBrokerBridge = new HashMap<>();

    partitionIds =
        IntStream.range(START_PARTITION_ID, START_PARTITION_ID + partitionCount)
            .boxed()
            .collect(Collectors.toList());

    clusterName = "zeebe-cluster-" + CLUSTER_COUNT.getAndIncrement();
  }

  public int getPartitionCount() {
    return partitionCount;
  }

  public int getReplicationFactor() {
    return replicationFactor;
  }

  public int getClusterSize() {
    return clusterSize;
  }

  @Override
  public Statement apply(final Statement base, final Description description) {
    final var statement = recordingExporterTestWatcher.apply(base, description);
    return temporaryFolder.apply(super.apply(statement, description), description);
  }

  @Override
  protected void before() throws IOException {
    LOG.debug("Starting ClusteringRule...");
    partitionLatch = new CountDownLatch(partitionCount);
    internalApiAddresses =
        IntStream.range(0, clusterSize).mapToObj(i -> SocketUtil.getNextAddress()).toList();
    // create brokers
    for (int nodeId = 0; nodeId < clusterSize; nodeId++) {
      getBroker(nodeId);
    }

    // start brokers
    final var brokersStarted = startBrokers();

    // create gateway
    gatewayResource = createGateway();
    closeables.add(gatewayResource);

    // create client
    client = createClient();

    try {
      brokersStarted.join();
      waitForTopology(
          assertion -> assertion.isComplete(clusterSize, partitionCount, replicationFactor));
      LOG.info("All brokers in topology {}", getTopologyFromClient());

    } catch (final Exception e) {
      // If the previous waits timeouts, the brokers are not closed automatically.
      after();
      throw new UncheckedExecutionException("Cluster start failed", e);
    }
  }

  @Override
  protected void after() {
    LOG.debug("Closing ClusteringRule...");
    closeables
        .descendingIterator()
        .forEachRemaining(
            autoCloseable -> {
              try {
                autoCloseable.close();
              } catch (final Exception e) {
                LOG.error("Failed to close managed resource {}", autoCloseable, e);
              }
            });

    // Previously we used `Collection#parallelStream` in an attempt to achieve the same but
    // that didn't work because requesting a parallel stream does not guarantee that
    // stopping the brokers will actually run in parallel.
    final var brokersToShutdown = new ArrayList<>(brokers.values());
    final var shutdownFutures =
        brokersToShutdown.stream()
            .map(b -> CompletableFuture.runAsync(b::close))
            .toArray(CompletableFuture[]::new);
    CompletableFuture.allOf(shutdownFutures)
        .exceptionally(
            t -> {
              LOG.error("Failed to close broker", t);
              return null;
            })
        .join();
    systemContexts
        .values()
        .forEach(
            ctx -> {
              try {
                ctx.getScheduler().close();
              } catch (final Exception e) {
                LOG.error("Failed to close scheduler", e);
              }
            });
    systemContexts.clear();
    clusterGossipers.values().forEach(ClusterGossiper::close);
    clusterGossipers.clear();
    brokers.clear();
    brokerCfgs.clear();
    logstreams.clear();
    partitionLeader.clear();
  }

  public Broker getBroker(final int nodeId) {
    return brokers.computeIfAbsent(nodeId, this::createBroker);
  }

  private CompletableFuture<Void> startBrokers() {
    //noinspection resource
    final var brokerStartFutures =
        brokers.values().stream()
            // Broker#start looks async but is actually sync (see Broker#internalStart).
            // Here we start all brokers in parallel on the common fork-join pool.
            // Previously we used `Collection#parallelStream` in an attempt to achieve the same but
            // that didn't work because requesting a parallel stream does not guarantee that
            // starting the brokers will actually run in parallel.
            .map(b -> CompletableFuture.runAsync(() -> b.start().join()))
            .toArray(CompletableFuture[]::new);
    return CompletableFuture.allOf(brokerStartFutures).orTimeout(120, TimeUnit.SECONDS);
  }

  private Broker createBroker(final int nodeId) {
    final var brokerBase = getBrokerBase(nodeId);
    final var brokerCfg = getBrokerCfg(nodeId);
    // set the initial contact points before validating the config
    final var contactPoints =
        internalApiAddresses.stream().map(NetUtil::toSocketAddressString).toList();
    // configure the internal api to use the generated port
    brokerCfg.getNetwork().getInternalApi().setPort(internalApiAddresses.get(nodeId).getPort());
    brokerCfg.getCluster().setInitialContactPoints(contactPoints);

    final var meterRegistry = new SimpleMeterRegistry();
    final var brokerSpringConfig = getBrokerConfiguration(brokerBase, brokerCfg);
    brokerSpringConfig.brokerIdMeterRegistryCustomizer().customize(meterRegistry);
    brokerCfg.init(brokerBase.getAbsolutePath());

    final var atomixCluster =
        new AtomixCluster(
            brokerSpringConfig.clusterConfig(),
            Version.from(VersionUtil.getVersion()),
            "Broker",
            meterRegistry);
    final var clusterGossiper = TestClusterFactory.createClusterGossiper(atomixCluster);
    clusterGossipers.put(nodeId, clusterGossiper);

    final var dataDirectory = new ResolvedDataDirectory(brokerCfg.getData().getDirectory());
    final var scheduler =
        new ActorSchedulerConfiguration(
                brokerSpringConfig.schedulerConfiguration(
                    brokerSpringConfig.actorPoolSizing(dataDirectory)),
                IdleStrategySupplier.ofDefault(),
                actorClockConfiguration,
                meterRegistry)
            .scheduler();

    final var brokerClientConfig = brokerSpringConfig.brokerClientConfig();
    final var brokerClientConfiguration =
        new BrokerClientConfiguration(
            brokerClientConfig,
            atomixCluster,
            GatewayActorScheduler.shared(scheduler),
            meterRegistry);
    final var topologyManager =
        brokerClientConfiguration.brokerTopologyManagerForEmbeddedBrokerClient();
    final var brokerClient = brokerClientConfiguration.brokerClient(topologyManager);

    final var systemContext =
        SystemContextTestFactory.singleTenant(
            brokerSpringConfig.shutdownTimeout(),
            brokerCfg,
            null,
            scheduler,
            atomixCluster,
            clusterGossiper,
            brokerClient,
            meterRegistry,
            EngineSecurityConfigurations.unauthenticatedAndUnauthorized(),
            null,
            null,
            null,
            (OidcClaimsProvider) (jwtClaims, tokenValue) -> jwtClaims,
            null,
            null,
            NodeIdProvider.staticProvider(brokerCfg.getCluster().getNodeId()),
            PhysicalTenantIds.DEFAULT);
    systemContexts.put(nodeId, systemContext);

    final var broker =
        new Broker(
            systemContext,
            getSpringBrokerBridge(nodeId),
            Collections.singletonList(new LeaderListener(partitionLatch, nodeId)));

    return broker;
  }

  private SpringBrokerBridge getSpringBrokerBridge(final int nodeId) {
    return springBrokerBridge.computeIfAbsent(nodeId, n -> new SpringBrokerBridge());
  }

  public boolean isBrokerHealthy(final int nodeId) {
    return getSpringBrokerBridge(nodeId)
        .getBrokerHealthCheckService()
        .orElseThrow()
        .isBrokerHealthy();
  }

  public BrokerBasedProperties getBrokerCfg(final int nodeId) {
    return brokerCfgs.computeIfAbsent(nodeId, this::createBrokerCfg);
  }

  private BrokerBasedProperties createBrokerCfg(final int nodeId) {
    final var brokerCfg = new BrokerBasedProperties();

    // build-in exporters
    if (ENABLE_DEBUG_EXPORTER) {
      DEBUG_EXPORTER.accept(brokerCfg);
    }
    TEST_RECORDER.accept(brokerCfg);

    // disable embedded gateway

    // configure cluster
    setCluster(nodeId, partitionCount, replicationFactor, clusterSize, clusterName)
        .accept(brokerCfg);
    if (nodeId > 0) {
      // all nodes have to join the same broker
      // https://github.com/zeebe-io/zeebe/issues/2012

      setInitialContactPoints(
              NetUtil.toSocketAddressString(
                  getBrokerCfg(0).getNetwork().getInternalApi().getAddress()))
          .accept(brokerCfg);
    }

    // same fast bootstrap settings as TestStandaloneBroker; the defaults make every cluster start
    // wait for the 30s bootstrap timeout because the gateway never reports a configuration
    brokerCfg
        .getCluster()
        .setConfigManager(
            new ConfigManagerCfg(
                new ClusterConfigurationGossiperConfig(
                    Duration.ofMillis(500),
                    Duration.ofMillis(500),
                    null,
                    Duration.ofMillis(500),
                    Duration.ofSeconds(5))));

    // By default, RocksDB takes 10% of the host memory per broker (FRACTION strategy), which adds
    // up quickly when many brokers run in the same JVM or many test forks run in parallel. Use
    // the minimum per partition (32 MiB) instead.
    final var rocksdbCfg = brokerCfg.getExperimental().getRocksdb();
    rocksdbCfg.setMemoryAllocationStrategy(MemoryAllocationStrategy.PARTITION);
    rocksdbCfg.setMemoryLimit(DataSize.ofBytes(RocksdbCfg.MINIMUM_PARTITION_MEMORY_LIMIT));

    // custom configurators
    brokerConfigurator.accept(brokerCfg);

    // set random port numbers
    assignSocketAddresses(brokerCfg);

    return brokerCfg;
  }

  protected File getBrokerBase(final int nodeId) {
    final var base = new File(temporaryFolder.getRoot(), String.valueOf(nodeId));
    if (!base.exists()) {
      base.mkdir();
    }

    return base;
  }

  private GatewayResource createGateway() {
    final List<String> initialContactPoints =
        brokerCfgs.values().stream()
            .map(
                brokerCfg ->
                    NetUtil.toSocketAddressString(
                        brokerCfg.getNetwork().getInternalApi().getAddress()))
            .collect(Collectors.toList());

    final var gatewayCfg = new GatewayBasedProperties();
    gatewayCfg
        .getCluster()
        .setInitialContactPoints(initialContactPoints)
        .setClusterName(clusterName);
    gatewayCfg.getNetwork().setPort(SocketUtil.getNextAddress().getPort());
    gatewayCfg.getCluster().setPort(SocketUtil.getNextAddress().getPort());
    // temporarily increase request time out, but we should make this configurable per test
    gatewayCfg.getCluster().setRequestTimeout(Duration.ofSeconds(45));
    // every stopBroker call waits until the gateway drops the member from its topology, so the
    // gateway must not use the 10s production failure timeout
    TestMembership.configureFastMembership(gatewayCfg.getCluster().getMembership());
    gatewayCfg.init();

    gatewayConfigurator.accept(gatewayCfg);

    return createGateway(gatewayCfg);
  }

  private GatewayResource createGateway(final GatewayBasedProperties gatewayCfg) {
    final var config = new GatewayBasedConfiguration(gatewayCfg, new LifecycleProperties());
    final var clusterConfig = config.clusterConfig();
    final var actorConfig = config.schedulerConfiguration();
    final var meterRegistry = new SimpleMeterRegistry();

    final ActorScheduler actorScheduler =
        new ActorSchedulerConfiguration(
                actorConfig,
                IdleStrategySupplier.ofDefault(),
                actorClockConfiguration,
                meterRegistry)
            .scheduler();

    final var clusterConfiguration =
        new AtomixClusterConfiguration(
            clusterConfig, config.schedulerIdentity(), meterRegistry, config.memberType());
    final var atomixCluster = clusterConfiguration.clusterAndGossiper().cluster();
    atomixCluster.start().join();

    final var dynamicClusterServices =
        new DynamicClusterServices(actorScheduler, atomixCluster, meterRegistry);
    final var clusterTopologyService =
        dynamicClusterServices.gatewayClusterTopologyService(
            gatewayCfg.getCluster().getConfigManager().gossip());

    final var brokerClientConfig = config.brokerClientConfig();
    final var brokerClientConfiguration =
        new BrokerClientConfiguration(
            brokerClientConfig,
            atomixCluster,
            GatewayActorScheduler.shared(actorScheduler),
            meterRegistry);
    final var topologyManager =
        brokerClientConfiguration.brokerTopologyManager(clusterTopologyService);
    final var brokerClient = brokerClientConfiguration.brokerClient(topologyManager);
    final var jobStreamClient =
        new JobStreamComponent()
            .jobStreamClient(
                GatewayActorScheduler.shared(actorScheduler), atomixCluster, meterRegistry);
    jobStreamClient.start().join();

    // before we can add the job stream client as a topology listener, we need to wait for the
    // topology to be set up, otherwise the callback may be lost
    topologyManager.addTopologyListener(jobStreamClient);

    final var gateway =
        GatewayTestFactory.create(
            gatewayCfg,
            EngineSecurityConfigurations.unauthenticatedAndUnauthorized(),
            brokerClient,
            actorScheduler,
            jobStreamClient.streamer(),
            null,
            null,
            meterRegistry,
            null);

    gateway.start().join();

    return new GatewayResource(
        gatewayCfg,
        actorScheduler,
        atomixCluster,
        brokerClient,
        jobStreamClient,
        gateway,
        meterRegistry,
        clusterTopologyService);
  }

  private CamundaClient createClient() {
    final CamundaClientBuilder camundaClientBuilder =
        CamundaClient.newClientBuilder()
            .grpcAddress(
                AddressUtil.composeGrpcAddress(
                    gatewayResource.gateway.getGatewayCfg().getNetwork().toSocketAddress(), true))
            .preferRestOverGrpc(false);

    clientConfigurator.accept(camundaClientBuilder);

    final CamundaClient client = camundaClientBuilder.build();
    closeables.add(client);
    return client;
  }

  public Topology getTopologyFromClient() {
    return Awaitility.await()
        .pollInterval(Duration.ofMillis(100))
        .atMost(Duration.ofSeconds(10))
        .ignoreExceptions()
        .until(() -> client.newTopologyRequest().send().join(), Objects::nonNull);
  }

  /** Returns the current leader for the given partition. */
  public BrokerInfo getLeaderForPartition(final int partition) {
    return Awaitility.await()
        .pollInterval(Duration.ofMillis(100))
        .atMost(Duration.ofSeconds(10))
        .until(
            () -> {
              final List<BrokerInfo> brokers = getTopologyFromClient().getBrokers();
              return extractPartitionLeader(brokers, partition);
            },
            Optional::isPresent)
        .orElseThrow();
  }

  private Optional<BrokerInfo> extractPartitionLeader(
      final List<BrokerInfo> brokers, final int partition) {
    return brokers.stream()
        .filter(
            b ->
                b.getPartitions().stream()
                    .anyMatch(p -> p.getPartitionId() == partition && p.isLeader()))
        .findFirst();
  }

  /**
   * Restarts broker, if the broker is still running it will be closed before.
   *
   * <p>Returns to the user if the broker is back in the cluster.
   */
  public void restartBroker(final int nodeId) {
    stopBrokerAndAwaitNewLeader(nodeId);
    startBroker(nodeId);
  }

  public void startBroker(final int nodeId) {
    final var broker = Objects.requireNonNull(getBroker(nodeId), "must get existing broker");
    //noinspection resource
    broker.start().join();

    waitForTopology(
        assertion ->
            assertion
                .containsBroker(nodeId)
                .hasLeaderForEachPartition(partitionCount)
                .hasExpectedReplicasCount(partitionCount, replicationFactor));
  }

  public void restartCluster() {
    final var brokers =
        getBrokers().stream().map(b -> b.getConfig().getCluster().getNodeId()).toList();
    brokers.forEach(this::stopBroker);
    brokers.forEach(this::getBroker);
    try {
      startBrokers().join();
      waitForTopology(
          assertion -> assertion.isComplete(clusterSize, partitionCount, replicationFactor));
    } catch (final Exception e) {
      LOG.error("Failed to restart cluster", e);
      Assertions.fail("Failed to restart cluster");
    }
  }

  public Collection<Broker> getBrokers() {
    return brokers.values();
  }

  public InetSocketAddress[] getOtherBrokers(final InetSocketAddress address) {
    return getBrokers().stream()
        .map(b -> b.getConfig().getNetwork().getCommandApi().getAddress())
        .filter(a -> !address.equals(a))
        .toArray(InetSocketAddress[]::new);
  }

  public BrokerInfo awaitOtherLeader(final int partitionId, final int previousLeader) {
    return Awaitility.await()
        .pollInterval(Duration.ofMillis(100))
        .atMost(Duration.ofMinutes(1))
        .ignoreExceptions()
        .until(
            () -> getLeaderForPartition(partitionId),
            (leader) -> leader.getNodeId() != previousLeader);
  }

  public void stepDown(final Broker broker, final int partitionId) {
    broker
        .getBrokerContext()
        .getPartitionManager()
        .getRaftPartition(partitionId)
        .getServer()
        .stepDown()
        .join();
  }

  public void disconnect(final Broker broker) {
    final var cluster = broker.getSystemContext().getCluster();
    LOGGER.debug(
        "Disconnecting node {} to cluster",
        broker.getSystemContext().getBrokerConfiguration().getCluster().getNodeId());
    ((NettyUnicastService) cluster.getUnicastService()).stop().join();
    ((NettyMessagingService) cluster.getMessagingService()).stop().join();
    broker.getBrokerContext().getApiMessagingService().stop().join();
  }

  public void connect(final Broker broker) {
    final var cluster = broker.getSystemContext().getCluster();

    LOGGER.debug(
        "Connecting node {} to cluster",
        broker.getSystemContext().getBrokerConfiguration().getCluster().getNodeId());
    ((NettyUnicastService) cluster.getUnicastService()).start().join();
    ((NettyMessagingService) cluster.getMessagingService()).start().join();
  }

  public void stopBrokerAndAwaitNewLeader(final int nodeId) {
    final Broker broker = brokers.get(nodeId);
    if (broker != null) {
      stopBroker(nodeId);
      waitForTopology(
          assertion ->
              assertion.doesNotContainBroker(nodeId).hasLeaderForEachPartition(partitionCount));
    }
  }

  public void stopBroker(final int nodeId) {
    final Broker broker = brokers.remove(nodeId);
    if (broker != null) {
      broker.close();
      final var clusterGossiper = clusterGossipers.remove(nodeId);
      if (clusterGossiper != null) {
        clusterGossiper.close();
      }
      waitForTopology(assertion -> assertion.doesNotContainBroker(nodeId));
      try {
        final var systemContext = systemContexts.remove(nodeId);
        if (systemContext != null) {
          systemContext.getScheduler().close();
        }
      } catch (final Exception e) {
        LangUtil.rethrowUnchecked(e);
      }

      broker.getSystemContext().getMeterRegistry().clear();
      broker.getSystemContext().getMeterRegistry().close();
    }
  }

  public void forceNewLeaderForPartition(final int expectedLeaderId, final int partitionId) {
    final var previousLeader = getCurrentLeaderForPartition(partitionId);
    final var expectedLeader = brokers.get(expectedLeaderId);

    if (previousLeader.getNodeId() == expectedLeaderId) {
      return;
    }

    final var serverOfExpectedLeader =
        expectedLeader
            .getBrokerContext()
            .getPartitionManager()
            .getRaftPartition(partitionId)
            .getServer();

    Awaitility.await("New leader of partition %s is %s".formatted(partitionId, expectedLeaderId))
        .pollInterval(Duration.ofMillis(500))
        .atMost(Duration.ofMinutes(1))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              assertThat(serverOfExpectedLeader.anoint())
                  .describedAs("Anoint request is successful")
                  .succeedsWithin(Duration.ofSeconds(15));
              final int currentLeaderId = getLeaderForPartition(partitionId).getNodeId();
              assertThat(currentLeaderId)
                  .withFailMessage(
                      "Expected the leader of partition %d to be %d, but was %d",
                      partitionId, expectedLeaderId, currentLeaderId)
                  .isEqualTo(expectedLeaderId);
            });
  }

  public void waitForTopology(final Consumer<TopologyAssert> assertions) {
    Awaitility.await("until topology satisfies a given condition")
        .pollInterval(Duration.ofMillis(100))
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var topology = getTopologyFromClient();
              assertions.accept(TopologyAssert.assertThat(topology));
            });
  }

  public long createProcessInstanceOnPartition(
      final int partitionId, final String bpmnProcessId, final Map<String, String> variables) {
    final BrokerCreateProcessInstanceRequest request =
        new BrokerCreateProcessInstanceRequest()
            .setBpmnProcessId(bpmnProcessId)
            .setVariables(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(variables)));

    request.setPartitionId(partitionId);
    request.setPartitionGroup(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);

    final BrokerResponse<ProcessInstanceCreationRecord> response =
        gatewayResource.gateway.getBrokerClient().sendRequestWithRetry(request).join();

    if (response.isResponse()) {
      return response.getResponse().getProcessInstanceKey();
    } else {
      throw new RuntimeException(
          "Failed to create process instance for bpmn process id "
              + bpmnProcessId
              + " on partition with id "
              + partitionId
              + ": "
              + response);
    }
  }

  public long createProcessInstanceOnPartition(final int partitionId, final String bpmnProcessId) {
    return createProcessInstanceOnPartition(partitionId, bpmnProcessId, Collections.emptyMap());
  }

  public InetSocketAddress getGatewayAddress() {
    return gatewayResource.gateway.getGatewayCfg().getNetwork().toSocketAddress();
  }

  public Gateway getGateway() {
    return gatewayResource.gateway;
  }

  public CamundaClient getClient() {
    return client;
  }

  public MutableClock getClock() {
    return actorClockConfiguration.getClockService().mutable().orElseThrow();
  }

  public List<Integer> getPartitionIds() {
    return partitionIds;
  }

  public List<Broker> getOtherBrokerObjects(final int leaderNodeId) {
    return brokers.keySet().stream()
        .filter(id -> id != leaderNodeId)
        .map(brokers::get)
        .collect(Collectors.toList());
  }

  public Path getSegmentsDirectory(final Broker broker) {
    final String dataDir = broker.getConfig().getData().getDirectory();
    return Paths.get(dataDir).resolve(RAFT_PARTITION_PATH);
  }

  /**
   * Writes entries until at least the given count of segments exist on all brokers. Automatically
   * accounts for offset log compaction to ensure that at least one segment will be deleted after
   * taking a snapshot.
   */
  public void fillSegments(final int minimumSegmentCount) {
    fillSegments(getBrokers(), minimumSegmentCount);
  }

  /**
   * Writes entries until at least the given count of segments exist on the given brokers.
   * Automatically accounts for offset log compaction to ensure that at least one segment will be
   * deleted after taking a snapshot.
   */
  public void fillSegments(final Collection<Broker> brokers, final int minimumSegmentCount) {
    final var logCompactionOffset =
        getBrokerCfg(0).getExperimental().getRaft().getPreferSnapshotReplicationThreshold();
    fillSegments(brokers, minimumSegmentCount, logCompactionOffset);
  }

  /**
   * Writes entries until at least the given count of segments exist on all brokers and at least the
   * given count of entries are written.
   */
  public void fillSegments(final int minimumSegmentCount, final int minimumWrittenEntries) {
    fillSegments(getBrokers(), minimumSegmentCount, minimumWrittenEntries);
  }

  /**
   * Writes entries until at least the given count of segments exist on the given brokers and at
   * least the given count of entries are written.
   */
  public void fillSegments(
      final Collection<Broker> brokers,
      final int minimumSegmentCount,
      final int minimumWrittenEntries) {
    var currentSegments = 0;
    var writtenEntries = 0;
    while (currentSegments < minimumSegmentCount || writtenEntries < minimumWrittenEntries) {
      publishMessage();
      currentSegments =
          brokers.stream().map(this::getSegmentsCount).min(Integer::compareTo).orElse(0);
      writtenEntries += 1;
    }
  }

  public void publishMessage() {
    client.newPublishMessageCommand().messageName("msg").correlationKey("key").send().join();
  }

  /**
   * Runs until a given number of segments are filled on all brokers. This is useful for publishing
   * messages until a segment is full, thus triggering log compaction.
   */
  public void runUntilSegmentsFilled(
      final Collection<Broker> brokers, final int segmentCount, final Runnable runnable) {
    while (brokers.stream().map(this::getSegmentsCount).allMatch(count -> count <= segmentCount)) {
      runnable.run();
    }
    runnable.run();
  }

  public int getSegmentsCount(final Broker broker) {
    return getSegments(broker).size();
  }

  Collection<Path> getSegments(final Broker broker) {
    try (final var files = Files.list(getSegmentsDirectory(broker))) {
      return files.filter(path -> path.toString().endsWith(".log")).collect(Collectors.toList());
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public SnapshotId waitForSnapshotAtBroker(final int nodeId) {
    return waitForNewSnapshotAtBroker(getBroker(nodeId), null);
  }

  public SnapshotId waitForSnapshotAtBroker(final Broker broker) {
    return waitForNewSnapshotAtBroker(broker, null);
  }

  public void takeSnapshot(final Broker broker) {
    broker.getBrokerContext().getBrokerAdminService().takeSnapshot();
  }

  public void triggerAndWaitForSnapshots() {
    // Ensure that the exporter positions are distributed to the followers
    getClock().addTime(ExporterDirectorContext.DEFAULT_DISTRIBUTION_INTERVAL);
    getBrokers().stream()
        .map(Broker::getBrokerContext)
        .map(BrokerContext::getBrokerAdminService)
        .forEach(BrokerAdminService::takeSnapshot);

    getBrokers()
        .forEach(
            broker ->
                Awaitility.await()
                    .pollInterval(2, TimeUnit.SECONDS)
                    .timeout(60, TimeUnit.SECONDS)
                    .until(
                        () -> {
                          // Trigger snapshot again in case snapshot is not already taken
                          broker.getBrokerContext().getBrokerAdminService().takeSnapshot();
                          return getSnapshot(broker);
                        },
                        Optional::isPresent));
  }

  /**
   * Waits until a newer snapshot than {@code previousSnapshot} has been committed on the given
   * {@code broker} and the previous ones have been removed. If {@code previousSnapshot} is null,
   * then this returns as soon as a new snapshot has been committed.
   *
   * @param broker the broker to check on
   * @param previousSnapshot the id of the previous expected snapshot
   * @return the id of the new snapshot
   */
  SnapshotId waitForNewSnapshotAtBroker(final Broker broker, final SnapshotId previousSnapshot) {
    return Awaitility.await(
            "Expected snapshot at partition one on broker: "
                + broker.getConfig().getCluster().getNodeId()
                + " with previous snapshot: "
                + previousSnapshot)
        .pollInterval(Duration.ofMillis(100))
        .atMost(Duration.ofMinutes(1))
        .until(
            () -> getSnapshot(broker, 1),
            latestSnapshot ->
                latestSnapshot.isPresent()
                    && (previousSnapshot == null
                        || latestSnapshot.get().compareTo(previousSnapshot) > 0))
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "Snapshot expected, but reference to snapshot is corrupted"));
  }

  private Optional<SnapshotId> getSnapshot(final Broker broker, final int partitionId) {

    final var partitions = broker.getBrokerContext().getBrokerAdminService().getPartitionStatus();
    final var partitionStatus = partitions.get(partitionId);

    return Optional.ofNullable(partitionStatus)
        .map(PartitionStatus::snapshotId)
        .map(id -> FileBasedSnapshotId.ofFileName(id).getOrThrow());
  }

  public Optional<SnapshotId> getSnapshot(final Broker broker) {
    return getSnapshot(broker, 1);
  }

  public LogStream getLogStream(final int partitionId) {
    return logstreams.get(partitionId);
  }

  // Future tests should not use the clustering rule anymore, and should be migrated away, as it has
  // to replicate all the wiring Spring is doing
  @Deprecated(forRemoval = true)
  private BrokerBasedConfiguration getBrokerConfiguration(
      final File brokerBase, final BrokerBasedProperties cfg) {
    final var workingDir =
        new WorkingDirectoryConfiguration.WorkingDirectory(brokerBase.toPath(), false);

    final var staticNodeIdProvider = NodeIdProvider.staticProvider(cfg.getCluster().getNodeId());
    return new BrokerBasedConfiguration(
        workingDir,
        staticNodeIdProvider,
        cfg,
        new LifecycleProperties(),
        PhysicalTenantResolver.of(new MockEnvironment(), new Camunda()));
  }

  public Leader getCurrentLeaderForPartition(final int partition) {
    return partitionLeader.get(partition);
  }

  public int stopAnyFollower() {
    final var leaderForPartition = getLeaderForPartition(START_PARTITION_ID);

    final var otherBrokerObjects = getOtherBrokerObjects(leaderForPartition.getNodeId());
    final var nodeId = otherBrokerObjects.get(0).getConfig().getCluster().getNodeId();
    stopBroker(nodeId);
    return nodeId;
  }

  private record GatewayResource(
      GatewayCfg config,
      ActorScheduler scheduler,
      AtomixCluster cluster,
      BrokerClient brokerClient,
      JobStreamClient jobStreamClient,
      Gateway gateway,
      MeterRegistry meterRegistry,
      GatewayClusterConfigurationService clusterTopologyService)
      implements AutoCloseable {

    @Override
    public void close() {
      CloseHelper.quietCloseAll(
          gateway,
          jobStreamClient,
          brokerClient,
          clusterTopologyService,
          scheduler,
          () -> cluster.stop().join(),
          meterRegistry::clear,
          meterRegistry::close);
    }
  }

  private class LeaderListener implements PartitionListener {

    private final CountDownLatch latch;
    private final int nodeId;

    LeaderListener(final CountDownLatch latch, final int nodeId) {
      this.latch = latch;
      this.nodeId = nodeId;
    }

    @Override
    public ActorFuture<Void> onBecomingFollower(final int partitionId, final long term) {
      return CompletableActorFuture.completed(null);
    }

    @Override
    public ActorFuture<Void> onBecomingLeader(
        final int partitionId,
        final long term,
        final LogStream logStream,
        final QueryService queryService) {
      logstreams.put(partitionId, logStream);
      latch.countDown();
      partitionLeader.put(partitionId, new Leader(nodeId, term, logStream));
      return CompletableActorFuture.completed(null);
    }

    @Override
    public ActorFuture<Void> onBecomingInactive(final int partitionId, final long term) {
      return CompletableActorFuture.completed(null);
    }
  }
}
