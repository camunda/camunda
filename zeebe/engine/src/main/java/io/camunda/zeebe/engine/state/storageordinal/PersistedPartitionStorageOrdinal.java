/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;

/** A storage ordinal with its lifecycle data, as the engine state of one partition stores it. */
public class PersistedPartitionStorageOrdinal extends UnpackedObject implements DbValue {

  /** The storage ordinal property, the key for the record */
  private final IntegerProperty storageOrdinalProp = new IntegerProperty("storageOrdinal");

  /** The lifecycle status of the storage ordinal on this partition */
  private final EnumProperty<StorageOrdinalStatus> statusProp =
      new EnumProperty<>("status", StorageOrdinalStatus.class, StorageOrdinalStatus.ACTIVE);

  /** The time of the last status change on this partition, in epoch milliseconds */
  private final LongProperty transitionedAtProp = new LongProperty("transitionedAt", -1L);

  /**
   * The scope id of the strategy that issued the storage ordinal, for example {@code global},
   * {@code partition:<partitionId>}, {@code key:<processDefinitionKey>} or {@code
   * processId:<bpmnProcessId>}.
   */
  private final StringProperty issuedByStrategyScopeProp =
      new StringProperty("issuedByStrategyScope", "");

  public PersistedPartitionStorageOrdinal() {
    super(4);
    declareProperty(storageOrdinalProp)
        .declareProperty(statusProp)
        .declareProperty(transitionedAtProp)
        .declareProperty(issuedByStrategyScopeProp);
  }

  public PersistedPartitionStorageOrdinal copy() {
    final PersistedPartitionStorageOrdinal copy = new PersistedPartitionStorageOrdinal();
    copy.copyFrom(this);
    return copy;
  }

  public PersistedPartitionStorageOrdinal wrap(
      final StorageOrdinalPartitionRecord storageOrdinalRecord) {
    setStorageOrdinal(storageOrdinalRecord.getStorageOrdinal())
        .setStatus(storageOrdinalRecord.getStatus())
        .setTransitionedAt(storageOrdinalRecord.getTransitionedAt())
        .setIssuedByStrategyScope(storageOrdinalRecord.getIssuedByStrategyScope());
    return this;
  }

  public int getStorageOrdinal() {
    return storageOrdinalProp.getValue();
  }

  public PersistedPartitionStorageOrdinal setStorageOrdinal(final int storageOrdinal) {
    storageOrdinalProp.setValue(storageOrdinal);
    return this;
  }

  public StorageOrdinalStatus getStatus() {
    return statusProp.getValue();
  }

  public PersistedPartitionStorageOrdinal setStatus(final StorageOrdinalStatus status) {
    statusProp.setValue(status);
    return this;
  }

  public long getTransitionedAt() {
    return transitionedAtProp.getValue();
  }

  public PersistedPartitionStorageOrdinal setTransitionedAt(final long transitionedAt) {
    transitionedAtProp.setValue(transitionedAt);
    return this;
  }

  public String getIssuedByStrategyScope() {
    return bufferAsString(issuedByStrategyScopeProp.getValue());
  }

  public PersistedPartitionStorageOrdinal setIssuedByStrategyScope(
      final String issuedByStrategyScope) {
    issuedByStrategyScopeProp.setValue(issuedByStrategyScope);
    return this;
  }
}
