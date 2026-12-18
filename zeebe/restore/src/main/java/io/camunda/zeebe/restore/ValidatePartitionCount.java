/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator.BackupNotValidException;
import java.util.OptionalLong;

/**
 * Validates that a backup was taken for the expected number of partitions.
 *
 * <p>A range restore ends its log at a checkpoint, which the restore validator already checked to
 * be taken with the expected partitions. A backup taken after that position only provides the log
 * up to it, and can have been taken after a scale up the restored log does not contain, so it is
 * not validated. A backup taken before it can have been taken before a scale up the restored log
 * contains, so it may hold fewer partitions, but never more. The backup the log ends at must hold
 * exactly the expected partitions. A restore of explicit backups requires all of them to.
 */
public final class ValidatePartitionCount implements BackupValidator {
  private final int expectedPartitionCount;
  private final OptionalLong restoredLogEnd;

  public ValidatePartitionCount(final int expectedPartitionCount) {
    this(expectedPartitionCount, OptionalLong.empty());
  }

  /**
   * @param restoredLogEnd the position the restored log ends at, or empty if it ends at the last
   *     backup's checkpoint
   */
  public ValidatePartitionCount(
      final int expectedPartitionCount, final OptionalLong restoredLogEnd) {
    this.expectedPartitionCount = expectedPartitionCount;
    this.restoredLogEnd = restoredLogEnd;
  }

  @Override
  public BackupStatus validateStatus(final BackupStatus status) throws BackupNotValidException {
    final var descriptor =
        status
            .descriptor()
            .orElseThrow(
                () -> new BackupNotValidException(status, "Backup does not have a descriptor"));
    final int numberOfPartitions = descriptor.numberOfPartitions();
    if (restoredLogEnd.isPresent()) {
      final long checkpointPosition = descriptor.checkpointPosition();
      if (checkpointPosition > restoredLogEnd.getAsLong()) {
        return status;
      }
      if (checkpointPosition < restoredLogEnd.getAsLong()
          && numberOfPartitions <= expectedPartitionCount) {
        return status;
      }
    }
    if (numberOfPartitions != expectedPartitionCount) {
      throw new BackupNotValidException(
          status,
          "Expected backup to have %d partitions, but has %d"
              .formatted(expectedPartitionCount, numberOfPartitions));
    }
    return status;
  }
}
