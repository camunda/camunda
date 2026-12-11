/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;

/**
 * @param numberOfPartitions the number of partitions the group had when the checkpoint was created,
 *     or {@link CheckpointRecord#UNKNOWN_NUMBER_OF_PARTITIONS} if it was not recorded
 */
public record Checkpoint(
    CheckpointType checkpointType,
    long checkpointId,
    long checkpointTimestamp,
    long checkpointPosition,
    long firstLogPosition,
    boolean contiguous,
    int numberOfPartitions) {

  public Checkpoint(
      final CheckpointType checkpointType,
      final long checkpointId,
      final long checkpointTimestamp,
      final long checkpointPosition,
      final long firstLogPosition,
      final boolean contiguous) {
    this(
        checkpointType,
        checkpointId,
        checkpointTimestamp,
        checkpointPosition,
        firstLogPosition,
        contiguous,
        CheckpointRecord.UNKNOWN_NUMBER_OF_PARTITIONS);
  }

  public Checkpoint(
      final CheckpointType checkpointType,
      final long checkpointId,
      final long checkpointTimestamp,
      final long checkpointPosition,
      final long firstLogPosition) {
    this(
        checkpointType,
        checkpointId,
        checkpointTimestamp,
        checkpointPosition,
        firstLogPosition,
        false);
  }
}
