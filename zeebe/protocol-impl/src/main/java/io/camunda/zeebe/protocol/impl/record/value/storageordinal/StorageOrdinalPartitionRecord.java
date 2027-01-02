/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.storageordinal;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalPartitionRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;

/** A storage ordinal with its lifecycle state, as one partition has it. */
public class StorageOrdinalPartitionRecord extends UnifiedRecordValue
    implements StorageOrdinalPartitionRecordValue {

  public static final StringValue PARTITION_ID_KEY = new StringValue("partitionId");
  public static final StringValue STORAGE_ORDINAL_KEY = new StringValue("storageOrdinal");
  public static final StringValue STATUS_KEY = new StringValue("status");
  public static final StringValue TRANSITIONED_AT_KEY = new StringValue("transitionedAt");
  public static final StringValue ISSUED_BY_STRATEGY_SCOPE_KEY =
      new StringValue("issuedByStrategyScope");
  public static final StringValue REPLACED_STORAGE_ORDINAL_KEY =
      new StringValue("replacedStorageOrdinal");

  private final IntegerProperty partitionIdProp = new IntegerProperty(PARTITION_ID_KEY, -1);

  private final IntegerProperty storageOrdinalProp = new IntegerProperty(STORAGE_ORDINAL_KEY, 0);

  private final EnumProperty<StorageOrdinalStatus> statusProp =
      new EnumProperty<>(STATUS_KEY, StorageOrdinalStatus.class, StorageOrdinalStatus.PENDING);

  /** The time when the status last changed. Each change of the status sets this time again. */
  private final LongProperty transitionedAtProp = new LongProperty(TRANSITIONED_AT_KEY, -1L);

  private final StringProperty issuedByStrategyScopeProp =
      new StringProperty(ISSUED_BY_STRATEGY_SCOPE_KEY, "");

  /**
   * The storage ordinal that this one replaces as the active storage ordinal of its scope. The
   * partition closes it, if it is the active one of the scope, before it makes this storage ordinal
   * active.
   */
  private final IntegerProperty replacedStorageOrdinalProp =
      new IntegerProperty(REPLACED_STORAGE_ORDINAL_KEY, -1);

  public StorageOrdinalPartitionRecord() {
    super(6);
    declareProperty(partitionIdProp)
        .declareProperty(storageOrdinalProp)
        .declareProperty(statusProp)
        .declareProperty(transitionedAtProp)
        .declareProperty(issuedByStrategyScopeProp)
        .declareProperty(replacedStorageOrdinalProp);
  }

  public StorageOrdinalPartitionRecord copy() {
    final StorageOrdinalPartitionRecord copy = new StorageOrdinalPartitionRecord();
    copy.copyFrom(this);
    return copy;
  }

  @Override
  public int getPartitionId() {
    return partitionIdProp.getValue();
  }

  public StorageOrdinalPartitionRecord setPartitionId(final int partitionId) {
    partitionIdProp.setValue(partitionId);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinalProp.getValue();
  }

  public StorageOrdinalPartitionRecord setStorageOrdinal(final int storageOrdinal) {
    storageOrdinalProp.setValue(storageOrdinal);
    return this;
  }

  @Override
  public StorageOrdinalStatus getStatus() {
    return statusProp.getValue();
  }

  public StorageOrdinalPartitionRecord setStatus(final StorageOrdinalStatus status) {
    statusProp.setValue(status);
    return this;
  }

  @Override
  public long getTransitionedAt() {
    return transitionedAtProp.getValue();
  }

  public StorageOrdinalPartitionRecord setTransitionedAt(final long transitionedAt) {
    transitionedAtProp.setValue(transitionedAt);
    return this;
  }

  @Override
  public String getIssuedByStrategyScope() {
    return bufferAsString(issuedByStrategyScopeProp.getValue());
  }

  public StorageOrdinalPartitionRecord setIssuedByStrategyScope(
      final String issuedByStrategyScope) {
    issuedByStrategyScopeProp.setValue(issuedByStrategyScope);
    return this;
  }

  @Override
  public int getReplacedStorageOrdinal() {
    return replacedStorageOrdinalProp.getValue();
  }

  public StorageOrdinalPartitionRecord setReplacedStorageOrdinal(final int replacedStorageOrdinal) {
    replacedStorageOrdinalProp.setValue(replacedStorageOrdinal);
    return this;
  }
}
