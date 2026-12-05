/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import io.atomix.primitive.partition.PartitionManagementService;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory.PartitionSettings;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.db.impl.rocksdb.RocksDBSnapshotFileInfoProvider;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The system partition is a Raft partition of its own, replicated on every broker and separate from
 * the data partitions. It runs no stream processor, no exporters and no state database.
 *
 * <p>It is the only partition of its own partition group, so its data directory ({@code
 * <data>/_system/partitions/0}) and its Raft message subjects ({@code _system-partition-0-*}) are
 * apart from the ones of the data partitions.
 */
@NullMarked
public final class SystemPartition {
  public static final PartitionId PARTITION_ID =
      new PartitionId(PartitionId.SYSTEM_PARTITION_GROUP, 0);

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;

  private final RaftPartition raftPartition;
  private final FileBasedSnapshotStore snapshotStore;
  private final MeterRegistry meterRegistry;

  private SystemPartition(
      final RaftPartition raftPartition,
      final FileBasedSnapshotStore snapshotStore,
      final MeterRegistry meterRegistry) {
    this.raftPartition = raftPartition;
    this.snapshotStore = snapshotStore;
    this.meterRegistry = meterRegistry;
  }

  /** Creates the system partition of this broker without starting it. */
  public static SystemPartition create(
      final BrokerCfg brokerCfg, final MeterRegistry brokerMeterRegistry) {
    final var metadata = SystemPartitionMembers.metadata(brokerCfg);
    final var localMember = brokerCfg.getCluster().getMemberId();
    if (!metadata.members().contains(localMember)) {
      throw new IllegalArgumentException(
          ("Expected broker %s to be a member of the system partition, but its members are %s;"
                  + " check the node id against the cluster size")
              .formatted(localMember, metadata.members()));
    }

    final var directory =
        RaftPartitionFactory.getPartitionDirectory(
            PARTITION_ID, brokerCfg.getData().getDirectory());
    try {
      FileUtil.ensureDirectoryExists(directory);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }

    final var meterRegistry =
        MicrometerUtil.wrap(brokerMeterRegistry, PartitionKeyNames.tags(PARTITION_ID));
    try {
      final var systemPartitionCfg = brokerCfg.getCluster().getSystemPartition();
      final var raftPartition =
          new RaftPartitionFactory(brokerCfg)
              .createRaftPartition(
                  metadata,
                  directory,
                  meterRegistry,
                  new PartitionSettings(
                      systemPartitionCfg.getLogSegmentSize().toBytes(),
                      systemPartitionCfg.getElectionTimeout(),
                      systemPartitionCfg.getHeartbeatInterval(),
                      systemPartitionCfg.isPriorityElectionEnabled()));
      // Raft needs a snapshot store to start. Nothing takes a snapshot of the system partition yet.
      final var snapshotStore =
          new FileBasedSnapshotStore(
              brokerCfg.getCluster().getNodeId(),
              PARTITION_ID,
              directory,
              new RocksDBSnapshotFileInfoProvider(),
              meterRegistry);

      return new SystemPartition(raftPartition, snapshotStore, meterRegistry);
    } catch (final RuntimeException e) {
      MicrometerUtil.close(meterRegistry);
      throw e;
    }
  }

  /**
   * Starts the Raft replica of this broker. The returned future completes once the replica is
   * bootstrapped locally, without waiting for it to catch up with a leader: that needs a quorum of
   * brokers, which may still be starting.
   */
  public ActorFuture<@Nullable Void> start(
      final ActorSchedulingService schedulingService,
      final PartitionManagementService managementService,
      final ConcurrencyControl concurrencyControl) {
    final ActorFuture<@Nullable Void> started = concurrencyControl.createFuture();
    concurrencyControl.runOnCompletion(
        schedulingService.submitActor(snapshotStore, SchedulingHints.ioBound()),
        (ok, storeError) -> {
          if (storeError != null) {
            MicrometerUtil.close(meterRegistry);
            started.completeExceptionally(storeError);
            return;
          }

          final CompletableFuture<RaftPartition> joined;
          try {
            joined = raftPartition.bootstrap(managementService, snapshotStore);
          } catch (final RuntimeException e) {
            concurrencyControl.runOnCompletion(
                stop(concurrencyControl), (stopped, stopError) -> started.completeExceptionally(e));
            return;
          }

          joined.whenComplete(
              (partition, error) -> {
                if (error != null) {
                  LOG.error("Failed to join the replication group of the system partition", error);
                }
              });
          started.complete(null);
        });
    return started;
  }

  /** Stops the Raft replica of this broker and releases its resources. */
  public ActorFuture<@Nullable Void> stop(final ConcurrencyControl concurrencyControl) {
    final ActorFuture<@Nullable Void> stopped = concurrencyControl.createFuture();
    raftPartition
        .close()
        .whenComplete(
            // completes on the Raft thread; continue on the caller's actor
            (ok, raftError) ->
                concurrencyControl.run(
                    () ->
                        concurrencyControl.runOnCompletion(
                            snapshotStore.closeAsync(),
                            (closed, storeError) -> {
                              MicrometerUtil.close(meterRegistry);
                              complete(stopped, raftError != null ? raftError : storeError);
                            })));
    return stopped;
  }

  public RaftPartition raftPartition() {
    return raftPartition;
  }

  private static void complete(
      final ActorFuture<@Nullable Void> future, final @Nullable Throwable error) {
    if (error != null) {
      future.completeExceptionally(error);
    } else {
      future.complete(null);
    }
  }
}
