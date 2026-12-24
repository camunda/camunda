/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator.BackupNotValidException;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

final class ValidatePartitionCountTest {

  @Test
  void shouldRejectABackupWithAnotherPartitionCount() {
    // given
    final var validator = new ValidatePartitionCount(2);

    // when / then
    assertThatThrownBy(() -> validator.validateStatus(backup(200, 3)))
        .isInstanceOf(BackupNotValidException.class)
        .hasMessageContaining("Expected backup to have 2 partitions, but has 3");
  }

  @Test
  void shouldRejectABackupWithAnotherPartitionCountTakenBeforeTheRestoredLogEnds() {
    // given
    final var validator = new ValidatePartitionCount(2, OptionalLong.of(150));

    // when / then
    assertThatThrownBy(() -> validator.validateStatus(backup(100, 3)))
        .isInstanceOf(BackupNotValidException.class)
        .hasMessageContaining("Expected backup to have 2 partitions, but has 3");
  }

  @Test
  void shouldRejectABackupWithAnotherPartitionCountThatTheRestoredLogEndsAt() {
    // given
    final var validator = new ValidatePartitionCount(2, OptionalLong.of(200));

    // when / then
    assertThatThrownBy(() -> validator.validateStatus(backup(200, 3)))
        .isInstanceOf(BackupNotValidException.class)
        .hasMessageContaining("Expected backup to have 2 partitions, but has 3");
  }

  @Test
  void shouldAcceptABackupWithAnotherPartitionCountTakenAfterTheRestoredLogEnds()
      throws BackupNotValidException {
    // given - the log is restored up to a marker at position 150, before a scale up to 3
    // partitions, and the backup that holds the log up to the marker was taken after it
    final var validator = new ValidatePartitionCount(2, OptionalLong.of(150));
    final var backupAfterScaleUp = backup(200, 3);

    // when
    final var validated = validator.validateStatus(backupAfterScaleUp);

    // then
    assertThat(validated).isSameAs(backupAfterScaleUp);
  }

  @Test
  void shouldAcceptABackupWithFewerPartitionsTakenBeforeTheRestoredLogEnds()
      throws BackupNotValidException {
    // given - the log is restored up to a checkpoint at position 250, taken with 3 partitions
    // after a scale up, and partitions 1 and 2 restore from a backup taken before the scale up
    final var validator = new ValidatePartitionCount(3, OptionalLong.of(250));
    final var backupBeforeScaleUp = backup(100, 2);

    // when
    final var validated = validator.validateStatus(backupBeforeScaleUp);

    // then
    assertThat(validated).isSameAs(backupBeforeScaleUp);
  }

  @Test
  void shouldRejectABackupWithFewerPartitionsThatTheRestoredLogEndsAt() {
    // given - the log ends at the backup's own checkpoint, so its partitions are restored
    final var validator = new ValidatePartitionCount(3, OptionalLong.of(100));

    // when / then
    assertThatThrownBy(() -> validator.validateStatus(backup(100, 2)))
        .isInstanceOf(BackupNotValidException.class)
        .hasMessageContaining("Expected backup to have 3 partitions, but has 2");
  }

  @Test
  void shouldRejectAnExplicitBackupWithFewerPartitions() {
    // given - a restore of explicit backups, which do not end at a checkpoint after them
    final var validator = new ValidatePartitionCount(3);

    // when / then
    assertThatThrownBy(() -> validator.validateStatus(backup(100, 2)))
        .isInstanceOf(BackupNotValidException.class)
        .hasMessageContaining("Expected backup to have 3 partitions, but has 2");
  }

  private static BackupStatus backup(final long checkpointPosition, final int partitionCount) {
    return new BackupStatusImpl(
        new BackupIdentifierImpl(1, 1, 1),
        Optional.of(
            new BackupDescriptorImpl(
                checkpointPosition,
                partitionCount,
                "test",
                Instant.now(),
                CheckpointType.SCHEDULED_BACKUP)),
        BackupStatusCode.COMPLETED,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }
}
