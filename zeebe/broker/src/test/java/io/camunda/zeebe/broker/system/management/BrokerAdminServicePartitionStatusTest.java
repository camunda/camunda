/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.management;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector;
import io.camunda.zeebe.broker.exporter.stream.ExporterPhase;
import io.camunda.zeebe.broker.partitioning.PartitionManager;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.stream.api.StreamClock;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.stream.impl.StreamProcessor.Phase;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class BrokerAdminServicePartitionStatusTest {

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension();

  private final PartitionManager partitionManager = mock(PartitionManager.class);
  private final BrokerAdminServiceImpl service =
      new BrokerAdminServiceImpl(() -> partitionManager, Duration.ofSeconds(1));

  @BeforeEach
  void setUp() {
    actorScheduler.submitActor(service).join();
  }

  @Test
  void shouldReportOtherPartitionsWhenAnExporterDoesNotRespond() {
    // given
    final var healthy = partition(1, CompletableActorFuture.completed(ExporterPhase.EXPORTING));
    final var blocked = partition(2, new CompletableActorFuture<>());
    when(partitionManager.getZeebePartitions()).thenReturn(List.of(healthy, blocked));

    // when
    final var status = service.getPartitionStatus();

    // then
    assertThat(status).containsOnlyKeys(1, 2);
    assertThat(status.get(1).role()).isEqualTo(Role.LEADER);
    assertThat(status.get(1).status()).isNull();
    assertThat(status.get(2))
        .isEqualTo(PartitionStatus.unknown("The partition did not respond within 1000 ms"));
  }

  @Test
  void shouldReportOtherPartitionsWhenThePartitionStatusFails() {
    // given
    final var healthy = partition(1, CompletableActorFuture.completed(ExporterPhase.EXPORTING));
    final var withoutProcessor =
        partition(2, CompletableActorFuture.completed(ExporterPhase.EXPORTING));
    when(withoutProcessor.getStreamProcessor())
        .thenReturn(CompletableActorFuture.completed(Optional.empty()));
    when(partitionManager.getZeebePartitions()).thenReturn(List.of(healthy, withoutProcessor));

    // when
    final var status = service.getPartitionStatus();

    // then
    assertThat(status).containsOnlyKeys(1, 2);
    assertThat(status.get(1).role()).isEqualTo(Role.LEADER);
    assertThat(status.get(2).status()).isEqualTo(PartitionStatus.UNKNOWN);
    assertThat(status.get(2).reason()).contains("No streamProcessor found for partition: 2");
  }

  @Test
  void shouldReportNoPartitionsBeforeTheyAreStarted() {
    // given
    when(partitionManager.getZeebePartitions()).thenReturn(List.of());

    // when - then
    assertThat(service.getPartitionStatus()).isEmpty();
  }

  @Test
  void shouldOnlySerializeTheMarkerOfUnknownPartitions() {
    // given
    final var mapper = new ObjectMapper();
    final var known =
        new PartitionStatus(Role.LEADER, 1L, null, null, null, null, 1L, null, null, null);

    // when
    final Map<?, ?> knownJson = mapper.convertValue(known, Map.class);
    final Map<?, ?> unknownJson =
        mapper.convertValue(PartitionStatus.unknown("timed out"), Map.class);

    // then
    assertThat(knownJson.containsKey("status")).isFalse();
    assertThat(knownJson.containsKey("reason")).isFalse();
    assertThat(unknownJson.get("status")).isEqualTo("UNKNOWN");
    assertThat(unknownJson.get("reason")).isEqualTo("timed out");
  }

  private static ZeebePartition partition(
      final int partitionId, final ActorFuture<ExporterPhase> exporterPhase) {
    final var clock = mock(StreamClock.class);
    when(clock.instant()).thenReturn(Instant.EPOCH);
    when(clock.currentModification())
        .thenReturn(StreamClock.ControllableStreamClock.Modification.none());

    final var streamProcessor = mock(StreamProcessor.class);
    when(streamProcessor.getLastProcessedPositionAsync())
        .thenReturn(CompletableActorFuture.completed(10L));
    when(streamProcessor.getCurrentPhase())
        .thenReturn(CompletableActorFuture.completed(Phase.PROCESSING));
    when(streamProcessor.getClock()).thenReturn(CompletableActorFuture.completed(clock));

    final var exporterDirector = mock(ExporterDirector.class);
    when(exporterDirector.getPhase()).thenReturn(exporterPhase);
    when(exporterDirector.getLowestPosition()).thenReturn(CompletableActorFuture.completed(10L));

    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.empty());

    final var partition = mock(ZeebePartition.class);
    when(partition.getPartitionId()).thenReturn(partitionId);
    when(partition.getCurrentRole()).thenReturn(CompletableActorFuture.completed(Role.LEADER));
    when(partition.getStreamProcessor())
        .thenReturn(CompletableActorFuture.completed(Optional.of(streamProcessor)));
    when(partition.getExporterDirector())
        .thenReturn(CompletableActorFuture.completed(Optional.of(exporterDirector)));
    when(partition.getSnapshotStore()).thenReturn(snapshotStore);
    when(partition.getHealthReport())
        .thenReturn(new HealthReport("partition", HealthStatus.HEALTHY, null, Map.of()));
    return partition;
  }
}
