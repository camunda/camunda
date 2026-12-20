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
import io.camunda.zeebe.protocol.record.value.StorageOrdinalManagementRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;

/** A storage ordinal with its lifecycle state and the strategies that issued and closed it. */
public class StorageOrdinalManagementRecord extends UnifiedRecordValue
    implements StorageOrdinalManagementRecordValue {

  public static final StringValue STORAGE_ORDINAL_KEY = new StringValue("storageOrdinal");
  public static final StringValue CREATED_AT_KEY = new StringValue("createdAt");
  public static final StringValue STATUS_KEY = new StringValue("status");
  public static final StringValue TRANSITIONED_AT_KEY = new StringValue("transitionedAt");
  public static final StringValue ISSUED_BY_STRATEGY_KEY = new StringValue("issuedByStrategy");
  public static final StringValue ISSUED_BY_STRATEGY_SCOPE_KEY =
      new StringValue("issuedByStrategyScope");
  public static final StringValue REPLACED_STORAGE_ORDINAL_KEY =
      new StringValue("replacedStorageOrdinal");
  public static final StringValue CLOSED_BY_STRATEGY_KEY = new StringValue("closedByStrategy");

  private final IntegerProperty storageOrdinalProp = new IntegerProperty(STORAGE_ORDINAL_KEY, 0);

  private final LongProperty createdAtProp = new LongProperty(CREATED_AT_KEY, -1L);

  private final EnumProperty<StorageOrdinalStatus> statusProp =
      new EnumProperty<>(STATUS_KEY, StorageOrdinalStatus.class, StorageOrdinalStatus.PENDING);

  /** The time when the status last changed. Each change of the status sets this time again. */
  private final LongProperty transitionedAtProp = new LongProperty(TRANSITIONED_AT_KEY, -1L);

  private final StringProperty issuedByStrategyProp =
      new StringProperty(ISSUED_BY_STRATEGY_KEY, "");

  private final StringProperty issuedByStrategyScopeProp =
      new StringProperty(ISSUED_BY_STRATEGY_SCOPE_KEY, "");

  private final IntegerProperty replacedStorageOrdinalProp =
      new IntegerProperty(REPLACED_STORAGE_ORDINAL_KEY, -1);

  private final StringProperty closedByStrategyProp =
      new StringProperty(CLOSED_BY_STRATEGY_KEY, "");

  public StorageOrdinalManagementRecord() {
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

  public StorageOrdinalManagementRecord copy() {
    final StorageOrdinalManagementRecord copy = new StorageOrdinalManagementRecord();
    copy.copyFrom(this);
    return copy;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinalProp.getValue();
  }

  public StorageOrdinalManagementRecord setStorageOrdinal(final int storageOrdinal) {
    storageOrdinalProp.setValue(storageOrdinal);
    return this;
  }

  @Override
  public long getCreatedAt() {
    return createdAtProp.getValue();
  }

  public StorageOrdinalManagementRecord setCreatedAt(final long createdAt) {
    createdAtProp.setValue(createdAt);
    return this;
  }

  @Override
  public StorageOrdinalStatus getStatus() {
    return statusProp.getValue();
  }

  public StorageOrdinalManagementRecord setStatus(final StorageOrdinalStatus status) {
    statusProp.setValue(status);
    return this;
  }

  @Override
  public long getTransitionedAt() {
    return transitionedAtProp.getValue();
  }

  public StorageOrdinalManagementRecord setTransitionedAt(final long transitionedAt) {
    transitionedAtProp.setValue(transitionedAt);
    return this;
  }

  @Override
  public String getIssuedByStrategy() {
    return bufferAsString(issuedByStrategyProp.getValue());
  }

  public StorageOrdinalManagementRecord setIssuedByStrategy(final String issuedByStrategy) {
    issuedByStrategyProp.setValue(issuedByStrategy);
    return this;
  }

  @Override
  public String getIssuedByStrategyScope() {
    return bufferAsString(issuedByStrategyScopeProp.getValue());
  }

  public StorageOrdinalManagementRecord setIssuedByStrategyScope(
      final String issuedByStrategyScope) {
    issuedByStrategyScopeProp.setValue(issuedByStrategyScope);
    return this;
  }

  @Override
  public int getReplacedStorageOrdinal() {
    return replacedStorageOrdinalProp.getValue();
  }

  public StorageOrdinalManagementRecord setReplacedStorageOrdinal(
      final int replacedStorageOrdinal) {
    replacedStorageOrdinalProp.setValue(replacedStorageOrdinal);
    return this;
  }

  @Override
  public String getClosedByStrategy() {
    return bufferAsString(closedByStrategyProp.getValue());
  }

  public StorageOrdinalManagementRecord setClosedByStrategy(final String closedByStrategy) {
    closedByStrategyProp.setValue(closedByStrategy);
    return this;
  }
}
