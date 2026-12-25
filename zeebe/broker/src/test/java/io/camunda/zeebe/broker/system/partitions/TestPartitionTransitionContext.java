/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions;

import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.backup.api.BackupManager;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.processing.CheckpointRecordsProcessor;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.broker.PartitionListener;
import io.camunda.zeebe.broker.backup.upload.LogUploadService;
import io.camunda.zeebe.broker.backup.upload.UploadProgressDistributionService;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector;
import io.camunda.zeebe.broker.logstreams.AtomixLogStorage;
import io.camunda.zeebe.broker.partitioning.PartitionAdminAccess;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManager;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.system.monitoring.HealthTreeMetrics;
import io.camunda.zeebe.broker.system.partitions.impl.AsyncSnapshotDirector;
import io.camunda.zeebe.broker.test.TestEngineFactory;
import io.camunda.zeebe.broker.transport.adminapi.AdminApiRequestHandler;
import io.camunda.zeebe.broker.transport.backupapi.BackupApiRequestHandler;
import io.camunda.zeebe.broker.transport.commandapi.CommandApiService;
import io.camunda.zeebe.broker.transport.partitionapi.InterPartitionCommandReceiverActor;
import io.camunda.zeebe.broker.transport.partitionapi.InterPartitionCommandSenderService;
import io.camunda.zeebe.broker.transport.snapshotapi.SnapshotApiRequestHandler;
import io.camunda.zeebe.db.SnapshotCopy;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.engine.api.EngineDependencies;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.state.QueryService;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.TestActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.health.ComponentTreeListener;
import io.camunda.zeebe.util.health.HealthMonitor;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Collection;
import java.util.List;

public class TestPartitionTransitionContext implements PartitionTransitionContext {

  private final SimpleMeterRegistry startupMeterRegistry = new SimpleMeterRegistry();

  private RaftPartition raftPartition;
  private Role currentRole;
  private long currentTerm;
  private HealthMonitor healthMonitor;
  private EngineDependencies engineDependencies;
  private final EngineFactory engineFactory = TestEngineFactory.create();
  private ExporterDirector exporterDirector;
  private LogStream logStream;
  private StreamProcessor streamProcessor;
  private ActorSchedulingService actorSchedulingService;
  private ZeebeDb zeebeDB;
  private StateController stateController;
  private ExporterRepository exporterRepository;
  private AtomixLogStorage logStorage;
  private BrokerCfg brokerCfg;
  private AsyncSnapshotDirector snapshotDirector;
  private QueryService queryService;
  private ConcurrencyControl concurrencyControl;
  private InterPartitionCommandReceiverActor interPartitionCommandReceiver;
  private DiskSpaceUsageMonitor diskSpaceUsageMonitor;
  private AtomixServerTransport gatewayBrokerTransport;
  private BackupApiRequestHandler backupApiRequestHandler;
  private SnapshotApiRequestHandler snapshotApiRequestHandler;
  private BrokerClient brokerClient;
  private BackupManager backupManager;
  private CheckpointRecordsProcessor checkpointRecordsProcessor;
  private BackupStore backupStore;
  private BackupCompressor backupCompressor;
  private PartitionMessagingService messagingService;
  private UploadProgress uploadProgress = UploadProgress.empty();
  private UploadProgressDistributionService uploadProgressDistributionService;
  private LogUploadService logUploadService;
  private SnapshotUploader snapshotUploader;
  private BackupFormatGate backupFormatGate = BackupFormatGate.alwaysLegacy();
  private PersistedSnapshotStore persistedSnapshotStore;
  private DynamicPartitionConfig partitionConfig;
  private ControllableStreamClock clock;
  private EngineSecurityConfig securityConfig;
  private MeterRegistry transitionMeterRegistry;
  private String brokerVersion = PartitionTransitionContext.super.getBrokerVersion();
  private boolean migrationsPerformed;
  private boolean migrationSnapshotTaken;
  private final ComponentTreeListener healthMetrics;
  private SnapshotCopy snapshotCopy;
  private ClusterConfigurationService clusterConfigurationService;
  private ClusterMembershipService membershipService;

  public TestPartitionTransitionContext() {
    transitionMeterRegistry =
        MicrometerUtil.wrap(
            startupMeterRegistry,
            PartitionKeyNames.tags(
                new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthMetrics = new HealthTreeMetrics(transitionMeterRegistry);
  }

  @Override
  public int getPartitionId() {
    return 1;
  }

  @Override
  public PartitionId partitionId() {
    return new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, getPartitionId());
  }

  @Override
  public RaftPartition getRaftPartition() {
    return raftPartition;
  }

  @Override
  public void notifyListenersOfBecameRaftLeader(final long newTerm) {}

  @Override
  public void notifyListenersOfBecameRaftFollower(final long newTerm) {}

  @Override
  public List<ActorFuture<Void>> notifyListenersOfBecomingLeader(final long newTerm) {
    return List.of(TestActorFuture.completedFuture(null));
  }

  @Override
  public List<ActorFuture<Void>> notifyListenersOfBecomingFollower(final long newTerm) {
    return List.of(TestActorFuture.completedFuture(null));
  }

  @Override
  public void notifyListenersOfBecomingInactive() {}

  @Override
  public Role getCurrentRole() {
    return currentRole;
  }

  @Override
  public long getCurrentTerm() {
    return currentTerm;
  }

  @Override
  public HealthMonitor getComponentHealthMonitor() {
    return healthMonitor;
  }

  @Override
  public StreamProcessor getStreamProcessor() {
    return streamProcessor;
  }

  @Override
  public ExporterDirector getExporterDirector() {
    return exporterDirector;
  }

  @Override
  public boolean shouldProcess() {
    return true;
  }

  @Override
  public void setDiskSpaceAvailable(final boolean b) {}

  @Override
  public void setPausedForTransfer(final boolean pausedForTransfer) {}

  @Override
  public TopologyManager getTopologyManager() {
    return null;
  }

  @Override
  public AdminApiRequestHandler getAdminApiService() {
    return null;
  }

  @Override
  public void setAdminApiRequestHandler(final AdminApiRequestHandler handler) {}

  @Override
  public PartitionAdminAccess getAdminAccess() {
    return null;
  }

  @Override
  public void setAdminAccess(final PartitionAdminAccess adminAccess) {}

  @Override
  public DynamicPartitionConfig getDynamicPartitionConfig() {
    return partitionConfig;
  }

  @Override
  public void setDynamicPartitionConfig(final DynamicPartitionConfig partitionConfig) {
    this.partitionConfig = partitionConfig;
  }

  @Override
  public SnapshotApiRequestHandler getSnapshotApiRequestHandler() {
    return snapshotApiRequestHandler;
  }

  @Override
  public void setSnapshotApiRequestHandler(
      final SnapshotApiRequestHandler snapshotApiRequestHandler) {
    this.snapshotApiRequestHandler = snapshotApiRequestHandler;
  }

  @Override
  public BrokerClient getBrokerClient() {
    return brokerClient;
  }

  public void setBrokerClient(final BrokerClient brokerClient) {
    this.brokerClient = brokerClient;
  }

  @Override
  public ControllableStreamClock getStreamClock() {
    return clock;
  }

  @Override
  public void setStreamClock(final ControllableStreamClock clock) {
    this.clock = clock;
  }

  @Override
  public int getPartitionCount() {
    return 1;
  }

  @Override
  public String getBrokerVersion() {
    return brokerVersion;
  }

  public void setBrokerVersion(final String version) {
    brokerVersion = version;
  }

  @Override
  public void setExporterDirector(final ExporterDirector exporterDirector) {
    this.exporterDirector = exporterDirector;
  }

  @Override
  public PartitionMessagingService getMessagingService() {
    return messagingService;
  }

  public void setMessagingService(final PartitionMessagingService messagingService) {
    this.messagingService = messagingService;
  }

  @Override
  public ClusterCommunicationService getClusterCommunicationService() {
    return null;
  }

  @Override
  public InterPartitionCommandReceiverActor getPartitionCommandReceiver() {
    return interPartitionCommandReceiver;
  }

  @Override
  public void setPartitionCommandReceiver(final InterPartitionCommandReceiverActor receiver) {
    interPartitionCommandReceiver = receiver;
  }

  @Override
  public InterPartitionCommandSenderService getPartitionCommandSender() {
    return null;
  }

  @Override
  public void setPartitionCommandSender(final InterPartitionCommandSenderService sender) {}

  @Override
  public Collection<ExporterDescriptor> getExportedDescriptors() {
    return exporterRepository.getExporters().values();
  }

  @Override
  public AtomixLogStorage getLogStorage() {
    return logStorage;
  }

  @Override
  public void setLogStorage(final AtomixLogStorage logStorage) {
    this.logStorage = logStorage;
  }

  @Override
  public int getMaxFragmentSize() {
    return 1;
  }

  @Override
  public BrokerCfg getBrokerCfg() {
    return brokerCfg;
  }

  @Override
  public EngineSecurityConfig getSecurityConfig() {
    return securityConfig;
  }

  @Override
  public QueryService getQueryService() {
    return queryService;
  }

  @Override
  public void setQueryService(final QueryService queryService) {
    this.queryService = queryService;
  }

  @Override
  public DiskSpaceUsageMonitor getDiskSpaceUsageMonitor() {
    return diskSpaceUsageMonitor;
  }

  @Override
  public AtomixServerTransport getGatewayBrokerTransport() {
    return gatewayBrokerTransport;
  }

  @Override
  public BackupApiRequestHandler getBackupApiRequestHandler() {
    return backupApiRequestHandler;
  }

  @Override
  public void setBackupApiRequestHandler(final BackupApiRequestHandler backupApiRequestHandler) {
    this.backupApiRequestHandler = backupApiRequestHandler;
  }

  @Override
  public BackupManager getBackupManager() {
    return backupManager;
  }

  @Override
  public void setBackupManager(final BackupManager backupManager) {
    this.backupManager = backupManager;
  }

  @Override
  public CheckpointRecordsProcessor getCheckpointProcessor() {
    return checkpointRecordsProcessor;
  }

  @Override
  public void setCheckpointProcessor(final CheckpointRecordsProcessor checkpointRecordsProcessor) {
    this.checkpointRecordsProcessor = checkpointRecordsProcessor;
  }

  @Override
  public BackupStore getBackupStore() {
    return backupStore;
  }

  @Override
  public void setBackupStore(final BackupStore backupStore) {
    this.backupStore = backupStore;
  }

  @Override
  public BackupCompressor getBackupCompressor() {
    return backupCompressor;
  }

  @Override
  public void setBackupCompressor(final BackupCompressor backupCompressor) {
    this.backupCompressor = backupCompressor;
  }

  @Override
  public UploadProgress getUploadProgress() {
    return uploadProgress;
  }

  public void setUploadProgress(final UploadProgress uploadProgress) {
    this.uploadProgress = uploadProgress;
  }

  @Override
  public UploadProgressDistributionService getUploadProgressDistributionService() {
    return uploadProgressDistributionService;
  }

  @Override
  public void setUploadProgressDistributionService(
      final UploadProgressDistributionService uploadProgressDistributionService) {
    this.uploadProgressDistributionService = uploadProgressDistributionService;
  }

  @Override
  public LogUploadService getLogUploadService() {
    return logUploadService;
  }

  @Override
  public void setLogUploadService(final LogUploadService logUploadService) {
    this.logUploadService = logUploadService;
  }

  @Override
  public SnapshotUploader getSnapshotUploader() {
    return snapshotUploader;
  }

  @Override
  public void setSnapshotUploader(final SnapshotUploader snapshotUploader) {
    this.snapshotUploader = snapshotUploader;
  }

  @Override
  public BackupFormatGate getBackupFormatGate() {
    return backupFormatGate;
  }

  @Override
  public void setBackupFormatGate(final BackupFormatGate backupFormatGate) {
    this.backupFormatGate = backupFormatGate;
  }

  @Override
  public MeterRegistry getPartitionStartupMeterRegistry() {
    return startupMeterRegistry;
  }

  @Override
  public MeterRegistry getPartitionTransitionMeterRegistry() {
    return transitionMeterRegistry;
  }

  @Override
  public void setPartitionTransitionMeterRegistry(final MeterRegistry transitionMeterRegistry) {
    this.transitionMeterRegistry = transitionMeterRegistry;
  }

  @Override
  public void markMigrationsDone() {
    migrationsPerformed = true;
  }

  @Override
  public boolean areMigrationsPerformed() {
    return migrationsPerformed;
  }

  @Override
  public void markMigrationSnapshotTaken() {
    migrationSnapshotTaken = true;
  }

  @Override
  public void resetMigrationSnapshotTaken() {
    migrationSnapshotTaken = false;
  }

  @Override
  public boolean isMigrationSnapshotTaken() {
    return migrationSnapshotTaken;
  }

  @Override
  public ComponentTreeListener getComponentTreeListener() {
    return healthMetrics;
  }

  @Override
  public ClusterMembershipService getMembershipService() {
    return membershipService;
  }

  @Override
  public void setMembershipService(final ClusterMembershipService membershipService) {
    this.membershipService = membershipService;
  }

  @Override
  public ClusterConfigurationService getClusterConfigurationService() {
    return clusterConfigurationService;
  }

  @Override
  public void setClusterConfigurationService(
      final ClusterConfigurationService clusterConfigurationService) {
    this.clusterConfigurationService = clusterConfigurationService;
  }

  public void setGatewayBrokerTransport(final AtomixServerTransport gatewayBrokerTransport) {
    this.gatewayBrokerTransport = gatewayBrokerTransport;
  }

  public void setDiskSpaceUsageMonitor(final DiskSpaceUsageMonitor diskSpaceUsageMonitor) {
    this.diskSpaceUsageMonitor = diskSpaceUsageMonitor;
  }

  public void setSecurityConfig(final EngineSecurityConfig securityConfig) {
    this.securityConfig = securityConfig;
  }

  public void setBrokerCfg(final BrokerCfg brokerCfg) {
    this.brokerCfg = brokerCfg;
  }

  @Override
  public void setStreamProcessor(final StreamProcessor streamProcessor) {
    this.streamProcessor = streamProcessor;
  }

  public void setComponentHealthMonitor(final HealthMonitor healthMonitor) {
    this.healthMonitor = healthMonitor;
  }

  @Override
  public void setCurrentTerm(final long term) {
    currentTerm = term;
  }

  @Override
  public void setCurrentRole(final Role role) {
    currentRole = role;
  }

  @Override
  public ActorSchedulingService getActorSchedulingService() {
    return actorSchedulingService;
  }

  public void setActorSchedulingService(final ActorSchedulingService actorSchedulingService) {
    this.actorSchedulingService = actorSchedulingService;
  }

  @Override
  public ZeebeDb getZeebeDb() {
    return zeebeDB;
  }

  @Override
  public void setZeebeDb(final ZeebeDb zeebeDb) {
    zeebeDB = zeebeDb;
  }

  @Override
  public CommandApiService getCommandApiService() {
    return null;
  }

  @Override
  public EngineDependencies getEngineDependencies() {
    return engineDependencies;
  }

  @Override
  public EngineFactory getEngineFactory() {
    return engineFactory;
  }

  @Override
  public ConcurrencyControl getConcurrencyControl() {
    return concurrencyControl;
  }

  @Override
  public void setConcurrencyControl(final ConcurrencyControl concurrencyControl) {
    this.concurrencyControl = concurrencyControl;
  }

  public void setEngineDependencies(final EngineDependencies engineDependencies) {
    this.engineDependencies = engineDependencies;
  }

  public void setRaftPartition(final RaftPartition raftPartition) {
    this.raftPartition = raftPartition;
  }

  public void setExporterRepository(final ExporterRepository exporterRepository) {
    this.exporterRepository = exporterRepository;
  }

  @Override
  public BrokerMemberId getMemberId() {
    return BrokerMemberId.from(0);
  }

  @Override
  public LogStream getLogStream() {
    return logStream;
  }

  @Override
  public void setLogStream(final LogStream logStream) {
    this.logStream = logStream;
  }

  @Override
  public AsyncSnapshotDirector getSnapshotDirector() {
    return snapshotDirector;
  }

  @Override
  public void setSnapshotDirector(final AsyncSnapshotDirector snapshotDirector) {
    this.snapshotDirector = snapshotDirector;
  }

  @Override
  public StateController getStateController() {
    return stateController;
  }

  @Override
  public SnapshotCopy snapshotCopy() {
    return snapshotCopy;
  }

  @Override
  public PersistedSnapshotStore getPersistedSnapshotStore() {
    return persistedSnapshotStore;
  }

  public void setPersistedSnapshotStore(final PersistedSnapshotStore persistedSnapshotStore) {
    this.persistedSnapshotStore = persistedSnapshotStore;
  }

  @Override
  public List<PartitionListener> getPartitionListeners() {
    return null;
  }

  @Override
  public PartitionContext getPartitionContext() {
    return null;
  }

  public void setStateController(final StateController stateController) {
    this.stateController = stateController;
  }
}
