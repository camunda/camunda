/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.partition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.primitive.partition.PartitionManagementService;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.impl.DefaultRaftServer;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.snapshots.ReceivableSnapshotStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How a partition starts a new server on a directory that a server may still use. */
final class RaftPartitionStartTest {
  private static final MemberId MEMBER_ID = MemberId.from("0");

  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final List<RaftPartition> partitions = new ArrayList<>();
  private final PartitionManagementService managementService = mock();
  private final ReceivableSnapshotStore snapshotStore = mock();
  @TempDir private Path directory;

  @BeforeEach
  void setUp() {
    final ClusterMembershipService membershipService = mock(RETURNS_DEEP_STUBS);
    when(membershipService.getLocalMember().id()).thenReturn(MEMBER_ID);
    when(managementService.getMembershipService()).thenReturn(membershipService);
    when(managementService.getMessagingService())
        .thenReturn(mock(ClusterCommunicationService.class));
  }

  @AfterEach
  void tearDown() {
    partitions.forEach(partition -> partition.close().join());
  }

  @Test
  void shouldNotOpenTheDirectoryOfARunningServer() throws IOException {
    // given a partition whose server runs
    newPartition().startWithoutConfiguration(managementService, snapshotStore).join();
    final var metaFile = metaFile();
    final FileTime written = Files.getLastModifiedTime(metaFile);

    // when another partition of the same directory starts a server
    final var start = newPartition().startWithoutConfiguration(managementService, snapshotStore);

    // then it fails without opening the files that the running server writes
    assertThat(start)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class);
    assertThat(Files.getLastModifiedTime(metaFile)).isEqualTo(written);
  }

  @Test
  void shouldReserveTheDirectoryBeforeOpeningStorage() throws Exception {
    // given the first start is inside server construction
    final var first = newPartition();
    final var other = newPartition();
    final var constructing = new CompletableFuture<Void>();
    final var resume = new CompletableFuture<Void>();
    final var messaging = managementService.getMessagingService();
    when(managementService.getMessagingService())
        .thenAnswer(
            invocation -> {
              constructing.complete(null);
              resume.orTimeout(10, TimeUnit.SECONDS).join();
              return messaging;
            });
    final var start =
        CompletableFuture.runAsync(
            () -> first.startWithoutConfiguration(managementService, snapshotStore).join());
    try {
      constructing.get(5, TimeUnit.SECONDS);
      // when another partition tries to join on the same directory
      final var join = other.join(Type.PASSIVE, managementService, snapshotStore);

      // then the second start fails before it constructs a server
      assertThat(join)
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalStateException.class);
      assertThat(other.getServer()).isNull();
    } finally {
      resume.complete(null);
      start.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldStopTheServerOfAStartThatFailed() {
    // given
    final var partition = newPartition();

    // when a start fails after its server was created
    final var start = partition.join(Type.INACTIVE, managementService, snapshotStore);

    // then the server that failed does not keep the directory
    assertThat(start).failsWithin(Duration.ofSeconds(10));
    assertThat(DefaultRaftServer.isDirectoryInUse(directory.toFile())).isFalse();
  }

  @Test
  void shouldKeepTheServerOfAFirstStartThatFailed() {
    // given
    final var partition = newPartition();

    // when the first start of the partition fails
    final var start = partition.join(Type.INACTIVE, managementService, snapshotStore);

    // then the partition still answers for its health, as the broker keeps monitoring it
    assertThat(start).failsWithin(Duration.ofSeconds(10));
    assertThat(partition.getServer()).isNotNull();
    assertThatCode(partition::getHealthReport).doesNotThrowAnyException();
  }

  private RaftPartition newPartition() {
    final var metadata =
        new PartitionMetadata(new PartitionId("group", 1), Set.of(), Map.of(), 1, MEMBER_ID);
    final var config = new RaftPartitionConfig();
    config.setStorageConfig(new RaftStorageConfig());
    final var partition = new RaftPartition(metadata, config, directory.toFile(), meterRegistry);
    partitions.add(partition);
    return partition;
  }

  private Path metaFile() throws IOException {
    return fileEndingWith(".meta");
  }

  private Path fileEndingWith(final String suffix) throws IOException {
    try (final Stream<Path> files = Files.list(directory)) {
      return files.filter(file -> file.toString().endsWith(suffix)).findFirst().orElseThrow();
    }
  }
}
