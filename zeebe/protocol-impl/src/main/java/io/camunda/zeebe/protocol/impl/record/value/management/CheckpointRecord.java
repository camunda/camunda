/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.management;

import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.value.management.CheckpointRecordValue;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@MsgpackObject
@NullMarked
public final class CheckpointRecord extends MsgpackBufferValue<CheckpointRecord>
    implements MsgpackRecordValue, CheckpointRecordValue {

  /**
   * {@link #getContiguousWithBackupPosition()} of a backup that must start a new range. It cannot
   * name a checkpoint, as log positions start at 1.
   */
  public static final long NOT_CONTIGUOUS = 0L;

  /**
   * {@link #getNumberOfPartitions()} of a checkpoint created while the partition count was not
   * known to be stable, such as while scaling, or by a broker that did not record it.
   */
  public static final int UNKNOWN_NUMBER_OF_PARTITIONS = 0;

  @Key("id")
  long checkpointId = -1L;

  @Key("position")
  long checkpointPosition = -1L;

  @Key("type")
  CheckpointType checkpointType = CheckpointType.MANUAL_BACKUP;

  long firstLogPosition = -1L;
  DirectBuffer snapshotId = Decoding.EMPTY;
  long contiguousWithBackupPosition = -1L;
  int numberOfPartitions = UNKNOWN_NUMBER_OF_PARTITIONS;
  long checkpointTimestamp = -1L;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public long getCheckpointId() {
    return checkpointId;
  }

  @Override
  public long getCheckpointPosition() {
    return checkpointPosition;
  }

  @Override
  public CheckpointType getCheckpointType() {
    return checkpointType;
  }

  @Override
  public long getFirstLogPosition() {
    return firstLogPosition;
  }

  @Override
  public String getSnapshotId() {
    return BufferUtil.bufferAsString(snapshotId);
  }

  @Override
  public long getContiguousWithBackupPosition() {
    return contiguousWithBackupPosition;
  }

  public CheckpointRecord setContiguousWithBackupPosition(final long backupPosition) {
    contiguousWithBackupPosition = backupPosition;
    return this;
  }

  @Override
  public int getNumberOfPartitions() {
    return numberOfPartitions;
  }

  public CheckpointRecord setNumberOfPartitions(final int numberOfPartitions) {
    this.numberOfPartitions = numberOfPartitions;
    return this;
  }

  @Override
  public long getCheckpointTimestamp() {
    return checkpointTimestamp;
  }

  /** Older records carry no creation time and must replay with their original timestamps. */
  public long checkpointTimestampOr(final long recordTimestamp) {
    final long timestamp = getCheckpointTimestamp();
    return timestamp >= 0 ? timestamp : recordTimestamp;
  }

  public CheckpointRecord setCheckpointTimestamp(final long checkpointTimestamp) {
    this.checkpointTimestamp = checkpointTimestamp;
    return this;
  }

  public CheckpointRecord setSnapshotId(final String snapshotId) {
    this.snapshotId = BufferUtil.wrapString(snapshotId);
    return this;
  }

  public CheckpointRecord setFirstLogPosition(final long firstLogPosition) {
    this.firstLogPosition = firstLogPosition;
    return this;
  }

  public CheckpointRecord setCheckpointType(@Nullable final CheckpointType checkpointType) {
    // the former EnumProperty threw a NullPointerException for null as well
    this.checkpointType = Objects.requireNonNull(checkpointType);
    return this;
  }

  public CheckpointRecord setCheckpointPosition(final long checkpointPosition) {
    this.checkpointPosition = checkpointPosition;
    return this;
  }

  public CheckpointRecord setCheckpointId(final long checkpointId) {
    this.checkpointId = checkpointId;
    return this;
  }

  @Override
  protected MsgpackCodec<CheckpointRecord> codec() {
    return CheckpointRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CheckpointRecord> ops() {
    return CheckpointRecordOps.INSTANCE;
  }
}
