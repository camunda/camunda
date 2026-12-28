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
import io.camunda.zeebe.broker.backup.upload.UploadProgressBroadcaster;
import io.camunda.zeebe.broker.backup.upload.UploadProgressDistributionService;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector;
import io.camunda.zeebe.broker.logstreams.AtomixLogStorage;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.monitoring.DiskSpaceUsageMonitor;
import io.camunda.zeebe.broker.system.partitions.impl.AsyncSnapshotDirector;
import io.camunda.zeebe.broker.transport.backupapi.BackupApiRequestHandler;
import io.camunda.zeebe.broker.transport.commandapi.CommandApiService;
import io.camunda.zeebe.broker.transport.partitionapi.InterPartitionCommandReceiverActor;
import io.camunda.zeebe.broker.transport.partitionapi.InterPartitionCommandSenderService;
import io.camunda.zeebe.broker.transport.snapshotapi.SnapshotApiRequestHandler;
import io.camunda.zeebe.db.SnapshotCopy;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.engine.api.EngineDependencies;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.state.QueryService;
import io.camunda.zeebe.exporter.api.context.ScheduledExecutorFactory;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.transport.impl.AtomixServerTransport;
import io.camunda.zeebe.util.health.ComponentTreeListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.util.Collection;
import java.util.List;
import org.jspecify.annotations.Nullable;

public interface PartitionTransitionContext extends PartitionContext {

  BrokerMemberId getMemberId();

  void setLogStream(LogStream logStream);

  AsyncSnapshotDirector getSnapshotDirector();

  void setSnapshotDirector(AsyncSnapshotDirector snapshotDirector);

  StateController getStateController();

  SnapshotCopy snapshotCopy();

  PersistedSnapshotStore getPersistedSnapshotStore();

  List<PartitionListener> getPartitionListeners();

  PartitionContext getPartitionContext();

  void setStreamProcessor(StreamProcessor streamProcessor);

  default OpenTelemetry getOpenTelemetry() {
    return OpenTelemetry.noop();
  }

  void setCurrentTerm(long term);

  void setCurrentRole(Role role);

  ActorSchedulingService getActorSchedulingService();

  ZeebeDb getZeebeDb();

  void setZeebeDb(ZeebeDb zeebeDb);

  CommandApiService getCommandApiService();

  EngineDependencies getEngineDependencies();

  EngineFactory getEngineFactory();

  ConcurrencyControl getConcurrencyControl();

  void setConcurrencyControl(ConcurrencyControl concurrencyControl);

  void setExporterDirector(ExporterDirector exporterDirector);

  default ScheduledExecutorFactory getScheduledExecutorFactory() {
    return ScheduledExecutorFactory.UNGATED;
  }

  PartitionMessagingService getMessagingService();

  ClusterCommunicationService getClusterCommunicationService();

  InterPartitionCommandReceiverActor getPartitionCommandReceiver();

  void setPartitionCommandReceiver(InterPartitionCommandReceiverActor receiver);

  InterPartitionCommandSenderService getPartitionCommandSender();

  void setPartitionCommandSender(InterPartitionCommandSenderService sender);

  Collection<ExporterDescriptor> getExportedDescriptors();

  AtomixLogStorage getLogStorage();

  void setLogStorage(AtomixLogStorage logStorage);

  int getMaxFragmentSize();

  /**
   * Returns the configuration for the physical tenant of this partition. This configuration
   * contains both the shared properties and the properties overridden for the physical tenant.
   */
  BrokerCfg getBrokerCfg();

  EngineSecurityConfig getSecurityConfig();

  QueryService getQueryService();

  void setQueryService(QueryService queryService);

  DiskSpaceUsageMonitor getDiskSpaceUsageMonitor();

  AtomixServerTransport getGatewayBrokerTransport();

  BrokerClient getBrokerClient();

  SnapshotApiRequestHandler getSnapshotApiRequestHandler();

  void setSnapshotApiRequestHandler(SnapshotApiRequestHandler snapshotApiRequestHandler);

  BackupApiRequestHandler getBackupApiRequestHandler();

  void setBackupApiRequestHandler(BackupApiRequestHandler backupApiRequestHandler);

  BackupManager getBackupManager();

  void setBackupManager(BackupManager backupManager);

  CheckpointRecordsProcessor getCheckpointProcessor();

  void setCheckpointProcessor(CheckpointRecordsProcessor checkpointRecordsProcessor);

  @Nullable BackupStore getBackupStore();

  void setBackupStore(@Nullable BackupStore backupStore);

  /** Runs CPU-intensive backup compression for all partitions of the physical tenant. */
  @Nullable BackupCompressor getBackupCompressor();

  void setBackupCompressor(@Nullable BackupCompressor backupCompressor);

  UploadProgress getUploadProgress();

  @Nullable UploadProgressDistributionService getUploadProgressDistributionService();

  void setUploadProgressDistributionService(
      @Nullable UploadProgressDistributionService uploadProgressDistributionService);

  /**
   * Returns the installed {@link UploadProgressDistributionService}, which only broadcasts on
   * leaders, or a no-op broadcaster when none is installed.
   */
  @Override
  default UploadProgressBroadcaster getUploadProgressBroadcaster() {
    final var service = getUploadProgressDistributionService();
    return service != null ? service : UploadProgressBroadcaster.noop();
  }

  @Nullable LogUploadService getLogUploadService();

  void setLogUploadService(@Nullable LogUploadService logUploadService);

  @Nullable SnapshotUploader getSnapshotUploader();

  void setSnapshotUploader(@Nullable SnapshotUploader snapshotUploader);

  /**
   * The single per-partition decision whether new backups use the streaming layout, shared by the
   * checkpoint snapshot reservation and the backup service so both make the same choice.
   */
  BackupFormatGate getBackupFormatGate();

  /** Only background snapshot archiving lets a streaming checkpoint skip its reservation. */
  default BackupFormatGate backgroundSnapshotGate() {
    return getBrokerCfg().getData().getBackup().getLogUploadInterval() == null
        ? BackupFormatGate.alwaysLegacy()
        : getBackupFormatGate();
  }

  void setBackupFormatGate(BackupFormatGate backupFormatGate);

  /**
   * Returns a meter registry which already has some common tags for the partition (so you can omit
   * adding it manually to your metrics), and which is created when the partition is bootstrapped or
   * joined, and closed when the partition is left or stopped.
   *
   * <p>Only use this if the state represented by the metrics is independent of the transition/role
   * of the partition.
   */
  MeterRegistry getPartitionStartupMeterRegistry();

  /**
   * Returns a meter registry which wraps around the {@link #getPartitionStartupMeterRegistry()},
   * and is created/closed along with partition transitions.
   *
   * <p>This is very useful to add metrics which depend on objects/state recreated during a
   * transition, and is typically the registry you want to use.
   */
  MeterRegistry getPartitionTransitionMeterRegistry();

  void setPartitionTransitionMeterRegistry(MeterRegistry transitionMeterRegistry);

  void markMigrationsDone();

  boolean areMigrationsPerformed();

  /**
   * Marks that a snapshot capturing the migrated state has been taken since this replica last ran
   * its migrations. A later role transition alone never un-sets this -- {@link
   * io.camunda.zeebe.broker.system.partitions.impl.MigrationSnapshotDirector} itself is recreated
   * on every transition, but the snapshot it already took keeps existing regardless. It can,
   * however, be reverted by {@link #resetMigrationSnapshotTaken()} when a *new* migration cycle
   * starts, e.g. because a received snapshot transfer reverted this replica to an older, unmigrated
   * version that needs to migrate again.
   */
  void markMigrationSnapshotTaken();

  /**
   * Invalidates a previously-marked {@link #markMigrationSnapshotTaken()} because a new migration
   * cycle is starting (see {@link #markMigrationsDone()}) -- whatever was true about a prior
   * migration's snapshot says nothing about whether *this* one has been snapshotted yet.
   */
  void resetMigrationSnapshotTaken();

  boolean isMigrationSnapshotTaken();

  ComponentTreeListener getComponentTreeListener();

  ClusterConfigurationService getClusterConfigurationService();

  void setClusterConfigurationService(ClusterConfigurationService clusterConfigurationService);

  ClusterMembershipService getMembershipService();

  void setMembershipService(ClusterMembershipService membershipService);
}
