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
