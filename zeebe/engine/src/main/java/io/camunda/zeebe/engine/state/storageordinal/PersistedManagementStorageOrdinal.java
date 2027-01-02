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
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;

/** A storage ordinal with its lifecycle data, as the engine state stores it. */
public class PersistedManagementStorageOrdinal extends UnpackedObject implements DbValue {

  /** The storage ordinal property, the key for the record */
  private final IntegerProperty storageOrdinalProp = new IntegerProperty("storageOrdinal");

  /** The time the storage ordinal was created, in epoch milliseconds */
  private final LongProperty createdAtProp = new LongProperty("createdAt", -1L);

  /** The lifecycle status of the storage ordinal */
  private final EnumProperty<StorageOrdinalStatus> statusProp =
      new EnumProperty<>("status", StorageOrdinalStatus.class, StorageOrdinalStatus.ACTIVE);

  /** The time of the last status change, in epoch milliseconds */
  private final LongProperty transitionedAtProp = new LongProperty("transitionedAt", -1L);

  /** The short code of the strategy that issued the storage ordinal */
  private final StringProperty issuedByStrategyProp = new StringProperty("issuedByStrategy", "");

  /**
   * The scope id of the strategy that issued the storage ordinal, for example {@code global},
   * {@code partition:<partitionId>}, {@code key:<processDefinitionKey>} or {@code
   * processId:<bpmnProcessId>}.
   */
  private final StringProperty issuedByStrategyScopeProp =
      new StringProperty("issuedByStrategyScope", "");

  /**
   * The storage ordinal that this one replaced as the active storage ordinal of its scope, or -1 if
   * there was none
   */
  private final IntegerProperty replacedStorageOrdinalProp =
      new IntegerProperty("replacedStorageOrdinal", -1);

  /** The short code of the strategy that closed the storage ordinal, empty before that */
  private final StringProperty closedByStrategyProp = new StringProperty("closedByStrategy", "");

  public PersistedManagementStorageOrdinal() {
    super(8);
    declareProperty(storageOrdinalProp)
        .declareProperty(createdAtProp)
        .declareProperty(statusProp)
        .declareProperty(transitionedAtProp)
        .declareProperty(issuedByStrategyProp)
        .declareProperty(issuedByStrategyScopeProp)
        .declareProperty(replacedStorageOrdinalProp)
        .declareProperty(closedByStrategyProp);
  }

  public PersistedManagementStorageOrdinal copy() {
    final PersistedManagementStorageOrdinal copy = new PersistedManagementStorageOrdinal();
    copy.copyFrom(this);
    return copy;
  }

  public PersistedManagementStorageOrdinal wrap(
      final StorageOrdinalManagementRecord storageOrdinalRecord) {
    setStorageOrdinal(storageOrdinalRecord.getStorageOrdinal())
        .setCreatedAt(storageOrdinalRecord.getCreatedAt())
        .setStatus(storageOrdinalRecord.getStatus())
        .setTransitionedAt(storageOrdinalRecord.getTransitionedAt())
        .setIssuedByStrategy(storageOrdinalRecord.getIssuedByStrategy())
        .setIssuedByStrategyScope(storageOrdinalRecord.getIssuedByStrategyScope())
        .setReplacedStorageOrdinal(storageOrdinalRecord.getReplacedStorageOrdinal())
        .setClosedByStrategy(storageOrdinalRecord.getClosedByStrategy());
    return this;
  }

  public int getStorageOrdinal() {
    return storageOrdinalProp.getValue();
  }

  public PersistedManagementStorageOrdinal setStorageOrdinal(final int storageOrdinal) {
    storageOrdinalProp.setValue(storageOrdinal);
    return this;
  }

  public long getCreatedAt() {
    return createdAtProp.getValue();
  }

  public PersistedManagementStorageOrdinal setCreatedAt(final long createdAt) {
    createdAtProp.setValue(createdAt);
    return this;
  }

  public StorageOrdinalStatus getStatus() {
    return statusProp.getValue();
  }

  public PersistedManagementStorageOrdinal setStatus(final StorageOrdinalStatus status) {
    statusProp.setValue(status);
    return this;
  }

  public long getTransitionedAt() {
    return transitionedAtProp.getValue();
  }

  public PersistedManagementStorageOrdinal setTransitionedAt(final long transitionedAt) {
    transitionedAtProp.setValue(transitionedAt);
    return this;
  }

  public String getIssuedByStrategy() {
    return bufferAsString(issuedByStrategyProp.getValue());
  }

  public PersistedManagementStorageOrdinal setIssuedByStrategy(final String issuedByStrategy) {
    issuedByStrategyProp.setValue(issuedByStrategy);
    return this;
  }

  public String getIssuedByStrategyScope() {
    return bufferAsString(issuedByStrategyScopeProp.getValue());
  }

  public PersistedManagementStorageOrdinal setIssuedByStrategyScope(
      final String issuedByStrategyScope) {
    issuedByStrategyScopeProp.setValue(issuedByStrategyScope);
    return this;
  }

  public int getReplacedStorageOrdinal() {
    return replacedStorageOrdinalProp.getValue();
  }

  public PersistedManagementStorageOrdinal setReplacedStorageOrdinal(
      final int replacedStorageOrdinal) {
    replacedStorageOrdinalProp.setValue(replacedStorageOrdinal);
    return this;
  }

  public String getClosedByStrategy() {
    return bufferAsString(closedByStrategyProp.getValue());
  }

  public PersistedManagementStorageOrdinal setClosedByStrategy(final String closedByStrategy) {
    closedByStrategyProp.setValue(closedByStrategy);
    return this;
  }
}
