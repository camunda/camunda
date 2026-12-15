/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.management;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.value.management.CheckpointRecordValue;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.jspecify.annotations.Nullable;

public class CheckpointRecord extends UnifiedRecordValue implements CheckpointRecordValue {

  /**
   * {@link #getContiguousWithBackupPosition()} of a backup whose log was verified not to continue
   * the previous backup without a gap. It cannot name a checkpoint, as log positions start at 1.
   */
  public static final long NOT_CONTIGUOUS = 0L;

  /**
   * {@link #getNumberOfPartitions()} of a checkpoint created while the partition count was not
   * known to be stable, such as while scaling, or by a broker that did not record it.
   */
  public static final int UNKNOWN_NUMBER_OF_PARTITIONS = 0;

  private static final String CHECKPOINT_ID_KEY = "id";
  private static final String CHECKPOINT_POSITION_KEY = "position";
  private static final String CHECKPOINT_TYPE_KEY = "type";

  private final LongProperty checkpointIdProperty = new LongProperty(CHECKPOINT_ID_KEY, -1L);
  private final LongProperty checkpointPositionProperty =
      new LongProperty(CHECKPOINT_POSITION_KEY, -1L);
  private final EnumProperty<CheckpointType> checkpointTypeProperty =
      new EnumProperty<>(CHECKPOINT_TYPE_KEY, CheckpointType.class, CheckpointType.MANUAL_BACKUP);
  private final LongProperty firstLogPositionProperty = new LongProperty("firstLogPosition", -1L);
  private final StringProperty snapshotIdProperty = new StringProperty("snapshotId", "");
  private final LongProperty contiguousWithBackupPositionProperty =
      new LongProperty("contiguousWithBackupPosition", -1L);
  private final IntegerProperty numberOfPartitionsProperty =
      new IntegerProperty("numberOfPartitions", UNKNOWN_NUMBER_OF_PARTITIONS);

  private final LongProperty checkpointTimestampProperty =
      new LongProperty("checkpointTimestamp", -1L);

  public CheckpointRecord() {
    super(8);
    declareProperty(checkpointIdProperty)
        .declareProperty(checkpointPositionProperty)
        .declareProperty(checkpointTypeProperty)
        .declareProperty(firstLogPositionProperty)
        .declareProperty(snapshotIdProperty)
        .declareProperty(contiguousWithBackupPositionProperty)
        .declareProperty(numberOfPartitionsProperty)
        .declareProperty(checkpointTimestampProperty);
  }

  @Override
  public long getCheckpointId() {
    return checkpointIdProperty.getValue();
  }

  @Override
  public long getCheckpointPosition() {
    return checkpointPositionProperty.getValue();
  }

  @Override
  public CheckpointType getCheckpointType() {
    return checkpointTypeProperty.getValue();
  }

  @Override
  public long getFirstLogPosition() {
    return firstLogPositionProperty.getValue();
  }

  @Override
  public String getSnapshotId() {
    return BufferUtil.bufferAsString(snapshotIdProperty.getValue());
  }

  @Override
  public long getContiguousWithBackupPosition() {
    return contiguousWithBackupPositionProperty.getValue();
  }

  public CheckpointRecord setContiguousWithBackupPosition(final long backupPosition) {
    contiguousWithBackupPositionProperty.setValue(backupPosition);
    return this;
  }

  @Override
  public int getNumberOfPartitions() {
    return numberOfPartitionsProperty.getValue();
  }

  public CheckpointRecord setNumberOfPartitions(final int numberOfPartitions) {
    numberOfPartitionsProperty.setValue(numberOfPartitions);
    return this;
  }

  /**
   * CREATE time in epoch milliseconds carried by CREATED and backup confirmations, or -1 if absent.
   */
  @JsonIgnore
  public long getCheckpointTimestamp() {
    return checkpointTimestampProperty.getValue();
  }

  /** Older records carry no creation time and must replay with their original timestamps. */
  public long checkpointTimestampOr(final long recordTimestamp) {
    final long timestamp = getCheckpointTimestamp();
    return timestamp >= 0 ? timestamp : recordTimestamp;
  }

  public CheckpointRecord setCheckpointTimestamp(final long checkpointTimestamp) {
    checkpointTimestampProperty.setValue(checkpointTimestamp);
    return this;
  }

  public CheckpointRecord setSnapshotId(final String snapshotId) {
    snapshotIdProperty.setValue(snapshotId);
    return this;
  }

  public CheckpointRecord setFirstLogPosition(final long firstLogPosition) {
    firstLogPositionProperty.setValue(firstLogPosition);
    return this;
  }

  public CheckpointRecord setCheckpointType(@Nullable final CheckpointType checkpointType) {
    checkpointTypeProperty.setValue(checkpointType);
    return this;
  }

  public CheckpointRecord setCheckpointPosition(final long checkpointPosition) {
    checkpointPositionProperty.setValue(checkpointPosition);
    return this;
  }

  public CheckpointRecord setCheckpointId(final long checkpointId) {
    checkpointIdProperty.setValue(checkpointId);
    return this;
  }
}
