/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.variable;

import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableSourceValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class VariableSourceRecord extends MsgpackBufferValue<VariableSourceRecord>
    implements MsgpackRecordValue, VariableSourceValue {

  //  public static final VariableSourceRecord API =
  //      new VariableSourceRecord().setType(VariableOperationType.API);
  //  public static final VariableSourceRecord NONE =
  //      new VariableSourceRecord().setType(VariableOperationType.UNKNOWN);

  // possible enhancements documented in https://github.com/camunda/camunda/issues/46970
  VariableOperationType type = VariableOperationType.UNKNOWN;
  long elementInstanceKey = -1L;
  DirectBuffer elementId = Decoding.EMPTY;
  int itemIndex = -1;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public VariableOperationType getType() {
    return Objects.requireNonNull(type);
  }

  public VariableSourceRecord setType(final VariableOperationType variableSourceType) {
    type = variableSourceType;
    return this;
  }

  @Override
  public long getElementInstanceKey() {
    return elementInstanceKey;
  }

  public VariableSourceRecord setElementInstanceKey(final long elementInstanceKey) {
    this.elementInstanceKey = elementInstanceKey;
    return this;
  }

  @Override
  public String getElementId() {
    return BufferUtil.bufferAsString(elementId);
  }

  public VariableSourceRecord setElementId(final String elementId) {
    this.elementId = BufferUtil.wrapString(elementId);
    return this;
  }

  /** Sets the element id. The record references the buffer, so it must not change afterwards. */
  public VariableSourceRecord setElementId(final DirectBuffer elementId) {
    this.elementId = new UnsafeBuffer(elementId);
    return this;
  }

  @Override
  public int getItemIndex() {
    return itemIndex;
  }

  public VariableSourceRecord setItemIndex(final int itemIndex) {
    this.itemIndex = itemIndex;
    return this;
  }

  /**
   * Copies the type, the element instance key and the item index. The element id is referenced, not
   * copied, so the buffer it points at must not change afterwards.
   */
  public void wrap(final VariableSourceRecord variableSourceRecord) {
    setType(variableSourceRecord.getType());
    setElementInstanceKey(variableSourceRecord.getElementInstanceKey());
    elementId = variableSourceRecord.elementId;
    setItemIndex(variableSourceRecord.getItemIndex());
  }

  public static VariableSourceRecord api() {
    return new VariableSourceRecord().setType(VariableOperationType.API);
  }

  public static VariableSourceRecord userTaskCompletion() {
    return new VariableSourceRecord().setType(VariableOperationType.USER_TASK_COMPLETION);
  }

  public static VariableSourceRecord none() {
    return new VariableSourceRecord().setType(VariableOperationType.UNKNOWN);
  }

  @Override
  protected MsgpackCodec<VariableSourceRecord> codec() {
    return VariableSourceRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<VariableSourceRecord> ops() {
    return VariableSourceRecordOps.INSTANCE;
  }
}
