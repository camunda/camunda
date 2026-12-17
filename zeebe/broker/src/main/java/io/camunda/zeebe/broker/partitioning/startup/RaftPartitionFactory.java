/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.startup;

import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.RaftThreadContextFactory;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.partition.RaftStorageConfig;
import io.atomix.raft.storage.log.CoalescedFlusher;
import io.atomix.raft.storage.log.DelayedFlusher;
import io.atomix.raft.storage.log.RaftLogFlusher;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.raft.ZeebeEntryValidator;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ExperimentalCfg;
import io.camunda.zeebe.broker.system.configuration.RaftCfg.FlushConfig;
import io.camunda.zeebe.util.FileUtil;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;

public final class RaftPartitionFactory {
  private static final Logger LOG = Loggers.SYSTEM_LOGGER;
  private final BrokerCfg brokerCfg;
  private final RaftThreadContextFactory threadContextFactory;

  public RaftPartitionFactory(final BrokerCfg brokerCfg) {
    this(brokerCfg, Optional::empty);
  }

  /**
   * @param threadGroupSupplier queried for each Raft thread context; returns the thread group of
   *     the physical tenant, or empty to inherit the creating thread's group
   */
  public RaftPartitionFactory(
      final BrokerCfg brokerCfg, final Supplier<Optional<ThreadGroup>> threadGroupSupplier) {
    this.brokerCfg = brokerCfg;
    threadContextFactory = new ThreadGroupRaftThreadContextFactory(threadGroupSupplier);
  }

  public RaftPartition createRaftPartition(
      final PartitionMetadata partitionMetadata, final MeterRegistry partitionMeterRegistry) {
    final var partitionDirectory =
        getPartitionDirectory(partitionMetadata.id(), brokerCfg.getData().getDirectory());
    try {
      if (FileUtil.isEmpty(partitionDirectory)) {
        LOG.info(
            "Root directory {} for partition {} is empty or does not exist. The partition {} is starting with no pre-existing data.",
            partitionDirectory,
            partitionMetadata.id(),
            partitionMetadata.id());
      }
      FileUtil.ensureDirectoryExists(partitionDirectory);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return createRaftPartition(partitionMetadata, partitionDirectory, partitionMeterRegistry);
  }

  public static Path getPartitionDirectory(
      final PartitionId partitionId, final String dataDirectory) {
    return Paths.get(dataDirectory)
        .resolve(partitionId.group())
        .resolve("partitions")
        .resolve(String.valueOf(partitionId.number()));
  }

  public RaftPartition createRaftPartition(
      final PartitionMetadata partitionMetadata,
      final Path partitionDirectory,
      final MeterRegistry partitionMeterRegistry) {
    return createRaftPartition(
        partitionMetadata,
        partitionDirectory,
        partitionMeterRegistry,
        new PartitionSettings(
            brokerCfg.getData().getLogSegmentSizeInBytes(),
            brokerCfg.getCluster().getElectionTimeout(),
            brokerCfg.getCluster().getHeartbeatInterval(),
            brokerCfg.getCluster().getRaft().isEnablePriorityElection()));
  }

  /**
   * Creates a Raft partition whose log segment size and election settings differ from the ones of
   * the data partitions. Every other setting is taken from the broker configuration.
   */
  public RaftPartition createRaftPartition(
      final PartitionMetadata partitionMetadata,
      final Path partitionDirectory,
      final MeterRegistry partitionMeterRegistry,
      final PartitionSettings settings) {
    final var storageConfig = new RaftStorageConfig();
    final var partitionConfig = new RaftPartitionConfig();

    final var maxMessageSize = brokerCfg.getNetwork().getMaxMessageSizeInBytes();
    final var segmentSize = settings.logSegmentSize();
    if (segmentSize < maxMessageSize) {
      throw new IllegalArgumentException(
          String.format(
              "Expected the raft segment size greater than the max message size of %s, but was %s.",
              maxMessageSize, segmentSize));
    }
    storageConfig.setSegmentSize(segmentSize);

    storageConfig.setFlusherFactory(
        createFlusherFactory(
            brokerCfg.getCluster().getRaft().getFlush(), brokerCfg.getExperimental()));
    storageConfig.setFreeDiskSpace(
        brokerCfg.getData().getDisk().getFreeSpace().getReplication().toBytes());
    storageConfig.setJournalIndexDensity(brokerCfg.getData().getLogIndexDensity());
    storageConfig.setSegmentAllocator(
        brokerCfg.getExperimental().getRaft().getSegmentPreallocationStrategy().segmentAllocator());
    storageConfig.setSlowFlushThreshold(brokerCfg.getData().getDisk().getSlowFlushThreshold());

    partitionConfig.setStorageConfig(storageConfig);
    partitionConfig.setEntryValidator(new ZeebeEntryValidator());
    partitionConfig.setMaxAppendBatchSize(
        (int) brokerCfg.getExperimental().getMaxAppendBatchSizeInBytes());
    partitionConfig.setMaxAppendsPerFollower(
        brokerCfg.getExperimental().getMaxAppendsPerFollower());
    partitionConfig.setPriorityElectionEnabled(settings.priorityElectionEnabled());
    partitionConfig.setSystemPartition(settings.systemPartition());
    partitionConfig.setElectionTimeout(settings.electionTimeout());
    partitionConfig.setHeartbeatInterval(settings.heartbeatInterval());
    partitionConfig.setRequestTimeout(brokerCfg.getExperimental().getRaft().getRequestTimeout());
    partitionConfig.setSnapshotRequestTimeout(
        brokerCfg.getExperimental().getRaft().getSnapshotRequestTimeout());
    partitionConfig.setSnapshotChunkSize(
        (int) brokerCfg.getExperimental().getRaft().getSnapshotChunkSize().toBytes());
    partitionConfig.setConfigurationChangeTimeout(
        brokerCfg.getExperimental().getRaft().getConfigurationChangeTimeout());
    partitionConfig.setJoinCatchUpTimeout(
        brokerCfg.getExperimental().getRaft().getJoinCatchUpTimeout());
    partitionConfig.setPromotionLagThreshold(
        brokerCfg.getExperimental().getRaft().getPromotionLagThreshold().toBytes());
    partitionConfig.setMaxQuorumResponseTimeout(
        brokerCfg.getExperimental().getRaft().getMaxQuorumResponseTimeout());
    partitionConfig.setMinStepDownFailureCount(
        brokerCfg.getExperimental().getRaft().getMinStepDownFailureCount());
    partitionConfig.setPreferSnapshotReplicationThreshold(
        brokerCfg.getExperimental().getRaft().getPreferSnapshotReplicationThreshold());
    partitionConfig.setRebalanceReplicationLagThreshold(
        brokerCfg.getCluster().getRaft().getRebalanceReplicationLagThreshold().toBytes());
    partitionConfig.setRebalanceReplicationTimeout(
        brokerCfg.getCluster().getRaft().getRebalanceReplicationTimeout());
    partitionConfig.setRebalanceMaxTransferAttempts(
        brokerCfg.getCluster().getRaft().getRebalanceMaxTransferAttempts());

    partitionConfig.setReceiveOnLegacySubject(
        brokerCfg.getExperimental().isReceiveOnLegacySubject());

    return new RaftPartition(
        partitionMetadata,
        partitionConfig,
        partitionDirectory.toFile(),
        partitionMeterRegistry,
        threadContextFactory);
  }

  private RaftLogFlusher.Factory createFlusherFactory(
      final FlushConfig config, final ExperimentalCfg experimental) {
    // for backwards compatibility; remove this and flatten when this is removed
    if (experimental.isDisableExplicitRaftFlush()) {
      return createFlusherFactory(new FlushConfig(false, Duration.ZERO));
    }

    return createFlusherFactory(config);
  }

  private RaftLogFlusher.Factory createFlusherFactory(final FlushConfig config) {
    if (config.enabled()) {
      final Duration delayTime = config.delayTime();
      if (delayTime.isZero()) {
        return threadFactory -> new CoalescedFlusher(threadFactory.createContext());
      }

      return threadFactory -> new DelayedFlusher(threadFactory.createContext(), delayTime);
    }

    Loggers.RAFT.warn(
        """
          Explicit Raft flush is disabled. Data will be flushed to disk only before a snapshot is \
          taken. This is generally unsafe and could lead to data loss or corruption. Make sure to \
          read the documentation regarding this feature.""");

    return RaftLogFlusher.Factory::noop;
  }

  /** The Raft settings that a partition can set apart from the other partitions of the broker. */
  public record PartitionSettings(
      long logSegmentSize,
      Duration electionTimeout,
      Duration heartbeatInterval,
      boolean priorityElectionEnabled,
      boolean systemPartition) {

    public PartitionSettings(
        final long logSegmentSize,
        final Duration electionTimeout,
        final Duration heartbeatInterval,
        final boolean priorityElectionEnabled) {
      this(logSegmentSize, electionTimeout, heartbeatInterval, priorityElectionEnabled, false);
    }
  }
}
