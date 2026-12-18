/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.adhocsubprocess;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.msgpack.value.ValueArray;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.value.AdHocSubProcessInstructionRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.ArrayList;
import java.util.List;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class AdHocSubProcessInstructionRecord
    extends MsgpackBufferValue<AdHocSubProcessInstructionRecord>
    implements MsgpackRecordValue, AdHocSubProcessInstructionRecordValue {

  long adHocSubProcessInstanceKey = -1L;
  final List<AdHocSubProcessActivateElementInstruction> activateElements = new ArrayList<>();
  boolean cancelRemainingInstances = false;
  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  boolean completionConditionFulfilled = false;
  int storageOrdinal = 0;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public long getAdHocSubProcessInstanceKey() {
    return adHocSubProcessInstanceKey;
  }

  public AdHocSubProcessInstructionRecord setAdHocSubProcessInstanceKey(
      final long adHocSubProcessInstanceKey) {
    this.adHocSubProcessInstanceKey = adHocSubProcessInstanceKey;
    return this;
  }

  @Override
  public List<AdHocSubProcessActivateElementInstructionValue> getActivateElements() {
    return activateElements.stream()
        .map(AdHocSubProcessActivateElementInstructionValue.class::cast)
        .toList();
  }

  @Override
  public boolean isCancelRemainingInstances() {
    return cancelRemainingInstances;
  }

  @Override
  public boolean isCompletionConditionFulfilled() {
    return completionConditionFulfilled;
  }

  public AdHocSubProcessInstructionRecord setCompletionConditionFulfilled(final boolean fulfilled) {
    completionConditionFulfilled = fulfilled;
    return this;
  }

  public AdHocSubProcessInstructionRecord setCancelRemainingInstances(
      final boolean cancelRemainingInstances) {
    this.cancelRemainingInstances = cancelRemainingInstances;
    return this;
  }

  /**
   * Returns the {@link ValueArray} of `activateElements` which then can have more elements
   * added/removed. This is used in setting up test scenarios.
   *
   * @return a {@link ValueArray} of flow nodes that can easily be added to.
   */
  @JsonIgnore
  public ValueArray<AdHocSubProcessActivateElementInstruction> activateElements() {
    return ValueArray.wrap(activateElements, AdHocSubProcessActivateElementInstruction::new);
  }

  @Override
  public String getTenantId() {
    return BufferUtil.bufferAsString(tenantId);
  }

  public AdHocSubProcessInstructionRecord setTenantId(final String tenantId) {
    this.tenantId = BufferUtil.wrapString(tenantId);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinal;
  }

  public AdHocSubProcessInstructionRecord setStorageOrdinal(final int storageOrdinal) {
    this.storageOrdinal = storageOrdinal;
    return this;
  }

  @Override
  protected MsgpackCodec<AdHocSubProcessInstructionRecord> codec() {
    return AdHocSubProcessInstructionRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<AdHocSubProcessInstructionRecord> ops() {
    return AdHocSubProcessInstructionRecordOps.INSTANCE;
  }
}
