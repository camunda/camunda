/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Instant;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Checks that {@link BackupMetadataModel} derives a confirmed backup's range like the confirmed
 * backup applier, so the restore oracles expect the ranges the brokers record.
 */
final class BackupMetadataModelTest {

  private static final Instant TIME = Instant.parse("2025-01-01T00:00:00Z");

  @Test
  void shouldStartANewRangeWhenTheVerifiedBackupWasDeletedBeforeTheConfirmation() {
    // given - backup 3 was verified to continue backup 2, which was deleted before backup 3 was
    // confirmed, so the latest backup is backup 1, which backup 3 was never verified against
    final var model = new BackupMetadataModel(1);
    model.recordConfirmedBackup(backup(1, 100, 1), -1);
    model.recordConfirmedBackup(backup(2, 200, 50), 100);
    model.deleteBackup(2);
    assertThat(model.isVerifiedContinuation(200, 300)).isFalse();

    // when - backup 3's log starts right after backup 1
    model.recordConfirmedBackup(backup(3, 300, 101), 200);

    // then
    assertThat(model.metadata().ranges())
        .containsExactly(new RangeEntry(1, 1), new RangeEntry(3, 3));
  }

  @Test
  void shouldExtendTheRangeWhenAnotherBackupWasConfirmedAfterTheVerifiedOne() {
    // given - backup 3 was verified to continue backup 1, and backup 2 was confirmed in between
    final var model = new BackupMetadataModel(1);
    model.recordConfirmedBackup(backup(1, 100, 1), -1);
    model.recordConfirmedBackup(backup(2, 200, 50), 100);

    // when - backup 3's log starts after backup 2, past a newer snapshot
    model.recordConfirmedBackup(backup(3, 300, 250), 100);

    // then - the log was verified from backup 1 up to backup 3, so it holds backup 2 too
    assertThat(model.metadata().ranges()).containsExactly(new RangeEntry(1, 3));
    assertThat(model.metadata().checkpoints().getLast().isExplicitlyContiguous()).isTrue();
  }

  @Test
  void shouldStartANewRangeWhenVerifiedNotToContinueTheLatestBackup() {
    // given
    final var model = new BackupMetadataModel(1);
    model.recordConfirmedBackup(backup(1, 100, 1), -1);

    // when - backup 2's log starts right after backup 1, but a gap was verified
    model.recordConfirmedBackup(backup(2, 200, 101), 0);

    // then
    assertThat(model.metadata().ranges())
        .containsExactly(new RangeEntry(1, 1), new RangeEntry(2, 2));
  }

  @Test
  void shouldDecideByTheFirstLogPositionWhenContinuityWasNotVerified() {
    // given
    final var model = new BackupMetadataModel(1);
    model.recordConfirmedBackup(backup(1, 100, 1), -1);

    // when - backup 2 includes backup 1's checkpoint, but backup 3 starts right after backup 2
    model.recordConfirmedBackup(backup(2, 200, 100), -1);
    model.recordConfirmedBackup(backup(3, 300, 201), -1);
    // A reused legacy manifest may not record a first log position at all.
    model.recordConfirmedBackup(
        new CheckpointEntry(
            4, 400, TIME.plusSeconds(4), CheckpointType.SCHEDULED_BACKUP, OptionalLong.empty()),
        -1);

    // then
    assertThat(model.metadata().ranges())
        .containsExactly(new RangeEntry(1, 2), new RangeEntry(3, 3), new RangeEntry(4, 4));
  }

  private static CheckpointEntry backup(
      final long checkpointId, final long position, final long firstLogPosition) {
    return new CheckpointEntry(
        checkpointId,
        position,
        TIME.plusSeconds(checkpointId),
        CheckpointType.SCHEDULED_BACKUP,
        OptionalLong.of(firstLogPosition));
  }
}
