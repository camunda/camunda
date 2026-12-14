/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.processing.state.DbBackupRangeState;
import io.camunda.zeebe.backup.processing.state.DbCheckpointMetadataState;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class CheckpointBackupConfirmedApplierTest {

  @Test
  void shouldExtendRangeWhenVerifiedContinuityMatchesLatestBackupEvenIfFirstLogPositionIsNewer() {
    // given
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);
    when(rangeState.findRangeContaining(1L)).thenReturn(Optional.of(new BackupRange(1L, 1L)));

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(2L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(400L)
            .setContiguousWithBackupPosition(100L);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then
    verify(rangeState).updateRangeEnd(1L, 2L);
    verify(metadataState)
        .addBackupCheckpoint(2L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 400L, true);
    assertThat(record.getContiguousWithBackupPosition()).isEqualTo(100L);
  }

  @Test
  void shouldExtendRangeWhenBackupWithinVerifiedLogWasConfirmedFirst() {
    // given - B3 verified continuity with B1 (position 100), but B2 (position 300) was confirmed
    // first, and the log from B1 to B3 was verified to have no gaps
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(2L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(300L);
    when(rangeState.findRangeContaining(2L)).thenReturn(Optional.of(new BackupRange(1L, 2L)));

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(3L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(400L)
            .setContiguousWithBackupPosition(100L);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then
    verify(rangeState).updateRangeEnd(1L, 3L);
    verify(rangeState, never()).startNewRange(anyLong());
    verify(metadataState)
        .addBackupCheckpoint(3L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 400L, true);
  }

  @Test
  void shouldStartNewRangeWhenVerifiedPredecessorWasDeletedBeforeConfirmation() {
    // given - B3 verified continuity with B2 (position 300), but B2 was deleted before B3
    // confirmed, so the latest backup rolled back to B1 (position 100)
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(3L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(400L)
            .setContiguousWithBackupPosition(300L);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then - B3 must not be merged into B1's range: only B2 -> B3 continuity was verified
    verify(rangeState).startNewRange(3L);
    verify(rangeState, never()).updateRangeEnd(anyLong(), anyLong());
    verify(metadataState)
        .addBackupCheckpoint(3L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 400L, false);
  }

  @Test
  void shouldStartNewRangeWhenVerifiedPredecessorWasDeletedEvenIfFirstLogPositionIsAdjacent() {
    // given - C verified continuity with B (position 300), but B was deleted before C confirmed,
    // so the latest backup rolled back to A (position 100); C's first log position directly
    // follows A's checkpoint position, but the log between A and B was never verified
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);
    when(rangeState.findRangeContaining(1L)).thenReturn(Optional.of(new BackupRange(1L, 1L)));

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(3L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(101L)
            .setContiguousWithBackupPosition(300L);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then - C starts its own range [C, C] instead of joining A's range as [A, C]
    verify(rangeState).startNewRange(3L);
    verify(rangeState, never()).updateRangeEnd(anyLong(), anyLong());
    verify(metadataState)
        .addBackupCheckpoint(3L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 101L, false);
  }

  @Test
  void shouldExtendRangeOnUnverifiedContinuityWhenFirstLogPositionIsAdjacent() {
    // given - a backup taken without verifying the log records no continuity, even in a current
    // version confirmation
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);
    when(rangeState.findRangeContaining(1L)).thenReturn(Optional.of(new BackupRange(1L, 1L)));

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(3L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(101L);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then - the adjacent boundary extends A's range to [A, C]
    assertThat(record.getContiguousWithBackupPosition()).isEqualTo(-1L);
    verify(rangeState).updateRangeEnd(1L, 3L);
    verify(rangeState, never()).startNewRange(anyLong());
    verify(metadataState)
        .addBackupCheckpoint(3L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 101L, false);
  }

  @Test
  void shouldIgnoreContiguousFlagOnLegacyVersion1Replay() {
    // given - v1 CONFIRMED_BACKUP record preserves legacy boundary-only semantics on replay
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(2L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(400L)
            .setContiguousWithBackupPosition(100L);

    // when
    applier.apply(record, 1_000L, 1);

    // then
    verify(rangeState).startNewRange(2L);
    verify(metadataState)
        .addBackupCheckpoint(2L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 400L, false);
  }

  @Test
  void shouldStartNewRangeWithoutVerifiedContinuityWhenFirstLogPositionExceedsPreviousCheckpoint() {
    // given
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(2L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(400L);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then
    verify(rangeState).startNewRange(2L);
    verify(metadataState)
        .addBackupCheckpoint(2L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 400L, false);
  }

  @Test
  void shouldStartNewRangeWhenGapWasVerifiedEvenIfFirstLogPositionIsAdjacent() {
    // given - the log was verified to miss entries after the latest backup, although the first
    // log position directly follows its checkpoint position
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);
    when(rangeState.findRangeContaining(1L)).thenReturn(Optional.of(new BackupRange(1L, 1L)));

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(2L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(101L)
            .setContiguousWithBackupPosition(CheckpointRecord.NOT_CONTIGUOUS);

    // when
    applier.apply(record, 1_000L, CheckpointBackupConfirmedApplier.CONTIGUOUS_RECORD_VERSION);

    // then - the verified gap wins over the adjacent boundary
    verify(rangeState).startNewRange(2L);
    verify(rangeState, never()).updateRangeEnd(anyLong(), anyLong());
    verify(metadataState)
        .addBackupCheckpoint(2L, 500L, 1_000L, CheckpointType.SCHEDULED_BACKUP, 101L, false);
  }

  @Test
  void shouldExtendRangeOnLegacyVersion1ReplayWhenFirstLogPositionIsAdjacent() {
    // given - a legacy confirmation without recorded continuity
    final var checkpointState = mock(CheckpointState.class);
    final var metadataState = mock(DbCheckpointMetadataState.class);
    final var rangeState = mock(DbBackupRangeState.class);
    when(checkpointState.getLatestBackupId()).thenReturn(1L);
    when(checkpointState.getLatestBackupPosition()).thenReturn(100L);
    when(rangeState.findRangeContaining(1L)).thenReturn(Optional.of(new BackupRange(1L, 1L)));

    final var applier =
        new CheckpointBackupConfirmedApplier(checkpointState, metadataState, rangeState, true);
    final var record =
        new CheckpointRecord()
            .setCheckpointId(2L)
            .setCheckpointPosition(500L)
            .setCheckpointType(CheckpointType.SCHEDULED_BACKUP)
            .setFirstLogPosition(101L);

    // when
    applier.apply(record, 1_000L, 1);

    // then - the adjacent boundary extends the range as it always did
    assertThat(record.getContiguousWithBackupPosition()).isEqualTo(-1L);
    verify(rangeState).updateRangeEnd(1L, 2L);
    verify(rangeState, never()).startNewRange(anyLong());
  }
}
