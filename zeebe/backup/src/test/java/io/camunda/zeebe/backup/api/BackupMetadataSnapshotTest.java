/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

final class BackupMetadataSnapshotTest {

  @Test
  void shouldHoldTheCheckpointsAppendedInOrder() {
    // given
    final var base =
        new BackupMetadataSnapshot(
            1, List.of(marker(1), marker(2)), List.of(new BackupRange(1, 2)));

    // when
    final var appended = base.withCheckpoint(2, marker(3)).withCheckpoint(3, marker(4));

    // then
    assertThat(appended.revision()).isEqualTo(3);
    assertThat(appended.checkpoints())
        .extracting(Checkpoint::checkpointId)
        .containsExactly(1L, 2L, 3L, 4L);
    assertThat(appended.ranges()).containsExactly(new BackupRange(1, 2));
    assertThat(appended)
        .isEqualTo(
            new BackupMetadataSnapshot(
                3,
                List.of(marker(1), marker(2), marker(3), marker(4)),
                List.of(new BackupRange(1, 2))));
  }

  @Test
  void shouldKeepSnapshotsAppendedToUnchanged() {
    // given - a marker appended to a snapshot whose transaction is rolled back
    final var committed = new BackupMetadataSnapshot(1, List.of(marker(1)), List.of());
    final var rolledBack = committed.withCheckpoint(2, marker(2));

    // when - the next marker is appended to the committed snapshot again
    final var next = committed.withCheckpoint(3, marker(3));

    // then
    assertThat(committed.checkpoints()).extracting(Checkpoint::checkpointId).containsExactly(1L);
    assertThat(rolledBack.checkpoints())
        .extracting(Checkpoint::checkpointId)
        .containsExactly(1L, 2L);
    assertThat(next.checkpoints()).extracting(Checkpoint::checkpointId).containsExactly(1L, 3L);
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = ThreadMode.SEPARATE_THREAD)
  void shouldAppendCheckpointsWithoutCopyingTheOnesBefore() {
    // given - copying the checkpoints on every append would copy about 10^11 of them
    final int count = 500_000;
    var snapshot = new BackupMetadataSnapshot(0, List.of(), List.of());

    // when
    for (int id = 1; id <= count; id++) {
      snapshot = snapshot.withCheckpoint(id, marker(id));
    }

    // then
    final var checkpoints = snapshot.checkpoints();
    assertThat(checkpoints).hasSize(count);
    assertThat(checkpoints.getFirst().checkpointId()).isOne();
    assertThat(checkpoints.getLast().checkpointId()).isEqualTo(count);
  }

  private static Checkpoint marker(final long id) {
    return new Checkpoint(CheckpointType.MARKER, id, id * 10, id * 1000, -1L);
  }
}
