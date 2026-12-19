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
 * <p>A backup taken after the position the restored log ends at is not validated: it only provides
 * the log up to that position, and can have been taken after a scale up that the restored log does
 * not contain.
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
    if (restoredLogEnd.isPresent()
        && descriptor.checkpointPosition() > restoredLogEnd.getAsLong()) {
      return status;
    }
    if (descriptor.numberOfPartitions() != expectedPartitionCount) {
      throw new BackupNotValidException(
          status,
          "Expected backup to have %d partitions, but has %d"
              .formatted(expectedPartitionCount, descriptor.numberOfPartitions()));
    }
    return status;
  }
}
