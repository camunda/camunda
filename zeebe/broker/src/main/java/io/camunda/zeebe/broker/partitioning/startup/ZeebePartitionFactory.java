/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.startup;

import io.atomix.cluster.BrokerMemberId;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.broker.PartitionListener;
import io.camunda.zeebe.broker.PartitionRaftListener;
import io.camunda.zeebe.broker.backup.upload.ClusterHistorySupplier;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.clustering.ClusterServices;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.logstreams.state.DbPositionSupplier;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.probe.RemoteProbeNotifier;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.RocksdbCfg;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.system.partitions.PartitionStartupAndTransitionContextImpl;
import io.camunda.zeebe.broker.system.partitions.PartitionStartupContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransition;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.StateController;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.broker.system.partitions.impl.AtomixPartitionMessagingService;
import io.camunda.zeebe.broker.system.partitions.impl.AtomixRecordEntrySupplierImpl;
import io.camunda.zeebe.broker.system.partitions.impl.PartitionProcessingState;
import io.camunda.zeebe.broker.system.partitions.impl.PartitionTransitionImpl;
import io.camunda.zeebe.broker.system.partitions.impl.StateControllerImpl;
import io.camunda.zeebe.broker.system.partitions.impl.steps.AdminApiRequestHandlerStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.BackupApiRequestHandlerStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.BackupServiceTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.BackupStoreTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.ExporterDirectorPartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.InterPartitionCommandServiceStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.LogStoragePartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.LogStreamPartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.LogUploadPartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.MetricsStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.MigrationTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.QueryServicePartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.SnapshotAfterMigrationTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.SnapshotApiHandlerTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.SnapshotDirectorPartitionTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.StreamProcessorTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.TenantBackupStore;
import io.camunda.zeebe.broker.system.partitions.impl.steps.UploadProgressTransitionStep;
import io.camunda.zeebe.broker.system.partitions.impl.steps.ZeebeDbPartitionTransitionStep;
import io.camunda.zeebe.broker.transport.commandapi.CommandApiService;
import io.camunda.zeebe.broker.transport.commandapi.CommandApiServiceTransitionStep;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.ZeebeDbFactory;
import io.camunda.zeebe.db.impl.rocksdb.RocksDBSnapshotCopy;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbResources;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.db.writebehind.WriteBehindZeebeDbFactory;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.engine.api.EngineDependencies;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.engine.processing.streamprocessor.ProbeNotifier;
import io.camunda.zeebe.exporter.api.context.ScheduledExecutorFactory;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.startup.StartupStep;
import io.camunda.zeebe.snapshots.ConstructableSnapshotStore;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.FeatureFlags;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ZeebePartitionFactory {

  public static final String DEFAULT_RUNTIME_DIRECTORY = "runtime";
  private static final Logger LOGGER = LoggerFactory.getLogger(ZeebePartitionFactory.class);
  private static final List<StartupStep<PartitionStartupContext>> STARTUP_STEPS = List.of();
  private final ActorSchedulingService actorSchedulingService;
  private final BrokerCfg brokerCfg;
  private final BrokerInfo localBroker;
  private final BrokerClient brokerClient;
  private final ClusterServices clusterServices;
  private final ExporterRepository exporterRepository;
  private final DiskSpaceUsageMonitor diskSpaceUsageMonitor;
  private final AtomixServerTransport gatewayBrokerTransport;
  private final JobStreamer jobStreamer;
  private final List<PartitionListener> partitionListeners;
  private final TopologyManagerImpl topologyManager;
  private final FeatureFlags featureFlags;
  private final List<PartitionRaftListener> partitionRaftListeners;
  private final EngineSecurityConfig securityConfig;
  private final SearchClientsProxy searchClientsProxy;
  private final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter;
  private final ClusterConfigurationService clusterConfigurationService;
  private final RocksDbResources rocksDbResources;
  private final TenantBackupStore tenantBackupStore;
  private final BackupCompressor backupCompressor;
  private final BackupReadRateLimiter backupReadRateLimiter;
  private final EngineFactory engineFactory;
  private final FanoutFactory hubFanoutFactory;
  private final OpenTelemetry openTelemetry;
  private final ScheduledExecutorFactory scheduledExecutorFactory;

  // The tenant's secret store registry, shared across its partitions: the caches are read on job
  // activation to inject resolved secrets and populated by the background secret-resolution flow.
  private final SecretStoreRegistry secretStoreRegistry;

  // One per broker, shared by the partitions of every physical tenant.
  private final ClusterBehaviorTracker clusterBehaviorTracker;

  public ZeebePartitionFactory(
      final ActorSchedulingService actorSchedulingService,
      final BrokerCfg brokerCfg,
      final BrokerInfo localBroker,
      final BrokerClient brokerClient,
      final ClusterServices clusterServices,
      final ExporterRepository exporterRepository,
      final DiskSpaceUsageMonitor diskSpaceUsageMonitor,
      final AtomixServerTransport gatewayBrokerTransport,
      final JobStreamer jobStreamer,
      final List<PartitionListener> partitionListeners,
      final List<PartitionRaftListener> partitionRaftListeners,
      final TopologyManagerImpl topologyManager,
      final FeatureFlags featureFlags,
      final EngineSecurityConfig securityConfig,
      final SearchClientsProxy searchClientsProxy,
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter,
      final ClusterConfigurationService clusterConfigurationService,
      final RocksDbResources rocksDbResources,
      final TenantBackupStore tenantBackupStore,
      final BackupCompressor backupCompressor,
      final BackupReadRateLimiter backupReadRateLimiter,
      final SecretStoreRegistry secretStoreRegistry,
      final ClusterBehaviorTracker clusterBehaviorTracker,
      final EngineFactory engineFactory,
      final FanoutFactory hubFanoutFactory,
      final OpenTelemetry openTelemetry,
      final ScheduledExecutorFactory scheduledExecutorFactory) {
    this.openTelemetry = openTelemetry;
    this.scheduledExecutorFactory = scheduledExecutorFactory;
    this.actorSchedulingService = actorSchedulingService;
    this.brokerCfg = brokerCfg;
    this.localBroker = localBroker;
    this.brokerClient = brokerClient;
    this.clusterServices = clusterServices;
    this.exporterRepository = exporterRepository;
    this.diskSpaceUsageMonitor = diskSpaceUsageMonitor;
    this.gatewayBrokerTransport = gatewayBrokerTransport;
    this.jobStreamer = jobStreamer;
    this.partitionListeners = partitionListeners;
    this.partitionRaftListeners = partitionRaftListeners;
    this.topologyManager = topologyManager;
    this.featureFlags = featureFlags;
    this.securityConfig = securityConfig;
    this.searchClientsProxy = searchClientsProxy;
    this.brokerRequestAuthorizationConverter = brokerRequestAuthorizationConverter;
    this.clusterConfigurationService = clusterConfigurationService;
    this.rocksDbResources = rocksDbResources;
    this.tenantBackupStore = tenantBackupStore;
    this.backupCompressor = backupCompressor;
    this.backupReadRateLimiter = backupReadRateLimiter;
    this.secretStoreRegistry = secretStoreRegistry;
    this.clusterBehaviorTracker = clusterBehaviorTracker;
    this.engineFactory = engineFactory;
    this.hubFanoutFactory = hubFanoutFactory;
  }

  public ZeebePartition constructPartition(
      final RaftPartition raftPartition,
      final FileBasedSnapshotStore snapshotStore,
      final DynamicPartitionConfig initialPartitionConfig,
      final BrokerHealthCheckService brokerHealthCheckService,
      final MeterRegistry partitionMeterRegistry,
      final CommandApiService commandApiService) {

    final var communicationService = clusterServices.getCommunicationService();
    final var membershipService = clusterServices.getMembershipService();
    final var probeNotifier =
        new RemoteProbeNotifier(clusterServices.getEventService(), raftPartition.id().group());
    final var engineDependencies = createEngineDependencies(featureFlags, probeNotifier);

    final var databaseCfg = brokerCfg.getExperimental().getRocksdb();
    final var consistencyChecks = brokerCfg.getExperimental().getConsistencyChecks();
    final var partitionId = raftPartition.id();
    final var rocksDbConfiguration = databaseCfg.createRocksDbConfiguration();

    final var zeebeFactory =
        new ZeebeRocksDbFactory<ZbColumnFamilies>(
            rocksDbConfiguration,
            consistencyChecks.getSettings(),
            new AccessMetricsConfiguration(databaseCfg.getAccessMetrics()),
            () -> MicrometerUtil.wrap(partitionMeterRegistry, PartitionKeyNames.tags(partitionId)),
            rocksDbResources);
    final UploadProgress uploadProgress = openOrCleanUploadProgress(raftPartition);
    final StateController stateController =
        createStateController(
            raftPartition,
            selectDbFactory(
                zeebeFactory,
                databaseCfg,
                "%s-%d".formatted(partitionId.group(), partitionId.number())),
            snapshotStore,
            snapshotStore,
            uploadProgress);

    final var snapshotCopy = new RocksDBSnapshotCopy(zeebeFactory);
    final var context =
        new PartitionStartupAndTransitionContextImpl(
            BrokerMemberId.from(localBroker.getZone(), localBroker.getNodeId()),
            brokerCfg.getCluster().getPartitionsCount(),
            communicationService,
            raftPartition,
            partitionListeners,
            partitionRaftListeners,
            new AtomixPartitionMessagingService(
                communicationService, membershipService, raftPartition::members),
            actorSchedulingService,
            brokerCfg,
            commandApiService,
            snapshotStore,
            snapshotCopy,
            brokerClient,
            stateController,
            engineDependencies,
            engineFactory,
            exporterRepository,
            new PartitionProcessingState(raftPartition),
            diskSpaceUsageMonitor,
            gatewayBrokerTransport,
            topologyManager,
            brokerHealthCheckService,
            securityConfig,
            partitionMeterRegistry,
            openTelemetry,
            scheduledExecutorFactory);
    context.setUploadProgress(uploadProgress);
    context.setDynamicPartitionConfig(initialPartitionConfig);
    context.setClusterConfigurationService(clusterConfigurationService);
    context.setBackupCompressor(backupCompressor);
    context.setBackupFormatGate(BackupServiceTransitionStep.streamingBackupFormatGate(context));
    context.setMembershipService(membershipService);

    final PartitionTransition newTransitionBehavior =
        new PartitionTransitionImpl(generateTransitionSteps());

    return new ZeebePartition(context, newTransitionBehavior, STARTUP_STEPS);
  }

  private List<PartitionTransitionStep> generateTransitionSteps() {
    return List.of(
        new MetricsStep(),
        new LogStoragePartitionTransitionStep(),
        new LogStreamPartitionTransitionStep(),
        new ZeebeDbPartitionTransitionStep(),
        new MigrationTransitionStep(),
        new QueryServicePartitionTransitionStep(),
        new BackupStoreTransitionStep(tenantBackupStore),
        new UploadProgressTransitionStep(),
        new LogUploadPartitionTransitionStep(backupReadRateLimiter),
        new BackupServiceTransitionStep(),
        new InterPartitionCommandServiceStep(),
        new StreamProcessorTransitionStep(),
        new CommandApiServiceTransitionStep(),
        new SnapshotDirectorPartitionTransitionStep(),
        new SnapshotAfterMigrationTransitionStep(),
        new SnapshotApiHandlerTransitionStep(),
        new ExporterDirectorPartitionTransitionStep(),
        new BackupApiRequestHandlerStep(),
        new AdminApiRequestHandlerStep());
  }

  private UploadProgress openOrCleanUploadProgress(final RaftPartition raftPartition) {
    final var partitionDirectory = raftPartition.dataDirectory().toPath();
    if (brokerCfg.getData().getBackup().getLogUploadInterval() != null) {
      return FileUploadProgress.open(partitionDirectory);
    }
    FileUploadProgress.deleteFiles(partitionDirectory);
    return UploadProgress.empty();
  }

  /**
   * Puts the write-behind cache in front of the partition's runtime DB if it is enabled. Snapshot
   * copies keep the RocksDB factory: they run as one bulk transaction.
   *
   * @param partitionName names the writer thread of the partition's DB
   */
  @VisibleForTesting
  static ZeebeDbFactory<ZbColumnFamilies> selectDbFactory(
      final ZeebeRocksDbFactory<ZbColumnFamilies> rocksDbFactory,
      final RocksdbCfg databaseCfg,
      final String partitionName) {
    final var writeBehind = databaseCfg.getWriteBehind();
    if (!writeBehind.isEnabled()) {
      return rocksDbFactory;
    }
    return new WriteBehindZeebeDbFactory<>(
        rocksDbFactory, writeBehind.createWriteBehindConfiguration(), partitionName);
  }

  private StateController createStateController(
      final RaftPartition raftPartition,
      final ZeebeDbFactory<ZbColumnFamilies> zeebeRocksDbFactory,
      final ConstructableSnapshotStore snapshotStore,
      final ConcurrencyControl concurrencyControl,
      final UploadProgress uploadProgress) {
    final Path runtimeDirectory =
        resolveRuntimeDirectory(brokerCfg, raftPartition.id(), raftPartition.dataDirectory());

    final var backupCfg = brokerCfg.getData().getBackup();
    return new StateControllerImpl(
        zeebeRocksDbFactory,
        snapshotStore,
        runtimeDirectory,
        new AtomixRecordEntrySupplierImpl(raftPartition.getServer()),
        zeebeDb ->
            new DbPositionSupplier(
                zeebeDb,
                backupCfg,
                uploadProgress,
                ClusterHistorySupplier.of(
                    () -> clusterConfigurationService, raftPartition.id().group())),
        concurrencyControl);
  }

  /**
   * Resolves the runtime directory for one partition. When {@code
   * data.primary-storage.runtime-directory} is not overridden per physical tenant, every tenant's
   * {@code BrokerCfg} resolves to the same root runtime directory, and partition numbers restart at
   * 1 per partition group — so the partition-group name must be part of the path, or two tenants'
   * same-numbered partitions collide on the same on-disk runtime directory.
   */
  @VisibleForTesting
  static Path resolveRuntimeDirectory(
      final BrokerCfg brokerCfg, final PartitionId partitionId, final File partitionDataDirectory) {
    if (!brokerCfg.getData().useSeparateRuntimeDirectory()) {
      return partitionDataDirectory.toPath().resolve(DEFAULT_RUNTIME_DIRECTORY);
    }

    final Path rootRuntimeDirectory =
        Paths.get(brokerCfg.getData().getRuntimeDirectory()).resolve(partitionId.group());
    try {
      FileUtil.ensureDirectoryExists(rootRuntimeDirectory);
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Runtime directory %s does not exist".formatted(rootRuntimeDirectory), e);
    }
    return rootRuntimeDirectory.resolve(String.valueOf(partitionId.number()));
  }

  private EngineDependencies createEngineDependencies(
      final FeatureFlags featureFlags, final ProbeNotifier probeNotifier) {
    return new EngineDependencies(
        brokerCfg.getCluster().getPartitionsCount(),
        featureFlags,
        jobStreamer,
        probeNotifier,
        searchClientsProxy,
        brokerRequestAuthorizationConverter,
        secretStoreRegistry,
        clusterBehaviorTracker,
        hubFanoutFactory);
  }
}
