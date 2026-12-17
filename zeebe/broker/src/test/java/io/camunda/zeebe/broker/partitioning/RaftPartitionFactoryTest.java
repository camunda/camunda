/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.storage.log.CoalescedFlusher;
import io.atomix.raft.storage.log.DelayedFlusher;
import io.atomix.raft.storage.log.RaftLogFlusher;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory;
import io.camunda.zeebe.broker.partitioning.startup.RaftPartitionFactory.PartitionSettings;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.RaftCfg.FlushConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

public final class RaftPartitionFactoryTest {
  @AutoClose MeterRegistry meterRegistry = new SimpleMeterRegistry();

  @Test
  void shouldCoalesceDurableFlushesByDefault() {
    assertFlusher(new BrokerCfg(), CoalescedFlusher.class);
  }

  @Test
  void shouldPreserveDelayedFlushes() {
    final var cfg = new BrokerCfg();
    cfg.getCluster().getRaft().setFlush(new FlushConfig(true, Duration.ofSeconds(1)));
    assertFlusher(cfg, DelayedFlusher.class);
  }

  @Test
  void shouldPreserveDisabledFlushes() {
    final var cfg = new BrokerCfg();
    cfg.getCluster().getRaft().setFlush(new FlushConfig(false, Duration.ZERO));
    assertFlusher(cfg, RaftLogFlusher.NoopFlusher.class);
  }

  private void assertFlusher(final BrokerCfg cfg, final Class<? extends RaftLogFlusher> type) {
    final var storage = buildRaftPartition(cfg).getPartitionConfig().getStorageConfig();
    try (final var flusher =
        storage.flusherFactory().createFlusher(() -> mock(ThreadContext.class))) {
      assertThat(flusher).isInstanceOf(type);
    }
  }

  @Test
  void shouldSetElectionTimeout() {
    // given
    final var expected = Duration.ofSeconds(15);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setElectionTimeout(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getElectionTimeout()).isEqualTo(expected);
  }

  @Test
  void shouldSetHeartbeatInterval() {
    // given
    final var expected = Duration.ofSeconds(10);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setHeartbeatInterval(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getHeartbeatInterval()).isEqualTo(expected);
  }

  @Test
  void shouldSetRaftRequestTimeout() {
    // given
    final var expected = Duration.ofSeconds(17);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setRequestTimeout(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getRequestTimeout()).isEqualTo(expected);
  }

  @Test
  void shouldUseDefaultElectionTimeoutAsRequestTimeoutWhenNeitherIsConfigured() {
    // given — neither requestTimeout nor electionTimeout is customized
    final var brokerCfg = new BrokerCfg();

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then — request timeout falls back to the default election timeout (2500 ms)
    assertThat(partition.getPartitionConfig().getRequestTimeout())
        .isEqualTo(Duration.ofMillis(2500));
  }

  @Test
  void shouldUseElectionTimeoutAsRequestTimeoutWhenNotConfigured() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setElectionTimeout(Duration.ofMillis(500));
    // requestTimeout is intentionally left unconfigured (null)

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getRequestTimeout())
        .isEqualTo(Duration.ofMillis(500));
  }

  @Test
  void shouldUseConfiguredRequestTimeoutOverElectionTimeout() {
    // given
    final var electionTimeout = Duration.ofMillis(500);
    final var requestTimeout = Duration.ofSeconds(3);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setElectionTimeout(electionTimeout);
    brokerCfg.getExperimental().getRaft().setRequestTimeout(requestTimeout);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getRequestTimeout()).isEqualTo(requestTimeout);
  }

  @Test
  void shouldSetRaftSnapshotRequestTimeout() {
    // given
    final var expected = Duration.ofSeconds(15);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setSnapshotRequestTimeout(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getSnapshotRequestTimeout()).isEqualTo(expected);
  }

  @Test
  void shouldSetRaftSnapshotChunkSize() {
    // given
    final var chunkSize = DataSize.ofMegabytes(2);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setSnapshotChunkSize(chunkSize);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getSnapshotChunkSize())
        .isEqualTo(chunkSize.toBytes());
  }

  @Test
  void shouldSetRaftConfigurationChangeTimeout() {
    // given
    final var expected = Duration.ofSeconds(15);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setConfigurationChangeTimeout(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getConfigurationChangeTimeout()).isEqualTo(expected);
  }

  @Test
  void shouldSetRaftMaxQuorumResponseTimeout() {
    // given
    final var expected = Duration.ofSeconds(13);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setMaxQuorumResponseTimeout(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getMaxQuorumResponseTimeout()).isEqualTo(expected);
  }

  @Test
  void shouldSetRaftMinStepDownFailureCount() {
    // given
    final int expected = 8;
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setMinStepDownFailureCount(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getMinStepDownFailureCount()).isEqualTo(expected);
  }

  @Test
  void shouldSetMaxAppendBatchSize() {
    // given
    final var expected = DataSize.ofMegabytes(123);
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().setMaxAppendBatchSize(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getMaxAppendBatchSize())
        .isEqualTo(expected.toBytes());
  }

  @Test
  void shouldSetMaxAppendsPerFollower() {
    // given
    final int expected = 11;
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().setMaxAppendsPerFollower(expected);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getMaxAppendsPerFollower()).isEqualTo(expected);
  }

  @Test
  void shouldEnablePriorityElection() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().getRaft().setEnablePriorityElection(true);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().isPriorityElectionEnabled()).isTrue();
  }

  @Test
  void shouldDisablePriorityElection() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().getRaft().setEnablePriorityElection(false);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().isPriorityElectionEnabled()).isFalse();
  }

  @Test
  void shouldSetPreferSnapshotReplicationThreshold() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setPreferSnapshotReplicationThreshold(1000);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    assertThat(partition.getPartitionConfig().getPreferSnapshotReplicationThreshold())
        .isEqualTo(1000);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldSetSegmentFilesPreallocation(final boolean value) {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().getRaft().setPreallocateSegmentFiles(value);

    // when
    final var partition = buildRaftPartition(brokerCfg);

    // then
    final var expected =
        brokerCfg.getExperimental().getRaft().getSegmentPreallocationStrategy().segmentAllocator();
    assertThat(partition.getPartitionConfig().getStorageConfig().getSegmentAllocator())
        .isEqualTo(expected);
  }

  @Test
  void shouldUsePartitionSettingsInsteadOfTheOnesOfTheDataPartitions(
      @TempDir final Path directory) {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().getRaft().setEnablePriorityElection(false);
    brokerCfg.getExperimental().init(brokerCfg, "");
    final var settings =
        new PartitionSettings(
            DataSize.ofMegabytes(32).toBytes(), Duration.ofSeconds(7), Duration.ofSeconds(3), true);

    // when
    final var partition =
        new RaftPartitionFactory(brokerCfg)
            .createRaftPartition(
                new PartitionMetadata(
                    new PartitionId("test", 1),
                    Set.of(MemberId.from("1")),
                    Map.of(),
                    1,
                    MemberId.from("1")),
                directory,
                meterRegistry,
                settings);

    // then
    final var config = partition.getPartitionConfig();
    assertThat(config.getStorageConfig().getSegmentSize()).isEqualTo(settings.logSegmentSize());
    assertThat(config.getElectionTimeout()).isEqualTo(settings.electionTimeout());
    assertThat(config.getHeartbeatInterval()).isEqualTo(settings.heartbeatInterval());
    assertThat(config.isPriorityElectionEnabled()).isTrue();
    assertThat(config.isSystemPartition()).isFalse();
  }

  @Test
  void shouldMarkThePartitionAsTheSystemPartitionOnlyWhenTheSettingsSayIt(
      @TempDir final Path directory) {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getExperimental().init(brokerCfg, "");
    final var metadata =
        new PartitionMetadata(
            new PartitionId("test", 1),
            Set.of(MemberId.from("1")),
            Map.of(),
            1,
            MemberId.from("1"));
    final var factory = new RaftPartitionFactory(brokerCfg);

    // when
    final var system =
        factory.createRaftPartition(
            metadata,
            directory.resolve("system"),
            meterRegistry,
            new PartitionSettings(
                DataSize.ofMegabytes(32).toBytes(),
                Duration.ofSeconds(7),
                Duration.ofSeconds(3),
                false,
                true));
    final var data = buildRaftPartition(brokerCfg);

    // then
    assertThat(system.getPartitionConfig().isSystemPartition()).isTrue();
    assertThat(data.getPartitionConfig().isSystemPartition()).isFalse();
  }

  private RaftPartition buildRaftPartition(final BrokerCfg brokerCfg) {
    brokerCfg.getExperimental().init(brokerCfg, "");
    return new RaftPartitionFactory(brokerCfg)
        .createRaftPartition(
            new PartitionMetadata(
                new PartitionId("test", 1),
                Set.of(MemberId.from("1")),
                Map.of(),
                1,
                MemberId.from("1")),
            meterRegistry);
  }
}
