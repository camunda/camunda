/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.encoding.EmbeddedRecordValues;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.value.NestedRecordValue;
import org.agrona.DirectBuffer;

@JsonIgnoreProperties("length")
@MsgpackObject
public final class NestedRecord extends MsgpackBufferValue<NestedRecord>
    implements NestedRecordValue {
  ValueType valueType = ValueType.NULL_VAL;
  int intent = Intent.NULL_VAL;

  @Raw(map = true)
  DirectBuffer recordValue = EmbeddedRecordValues.EMPTY_MAP;

  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public ValueType getValueType() {
    return valueType;
  }

  @Override
  public Intent getIntent() {
    final int intentValue = intent;
    if (intentValue < 0 || intentValue > Short.MAX_VALUE) {
      throw new IllegalStateException(
          String.format(
              "Expected to read the intent, but it's persisted value '%d' is not a short integer",
              intentValue));
    }
    return Intent.fromProtocolValue(getValueType(), (short) intentValue);
  }

  @Override
  public MsgpackRecordValue getRecordValue() {
    return EmbeddedRecordValues.decode(valueType, recordValue);
  }

  public NestedRecord setRecordValue(final MsgpackRecordValue recordValue) {
    this.recordValue = EmbeddedRecordValues.encode(recordValue);
    return this;
  }

  public NestedRecord setIntent(final Intent intent) {
    this.intent = intent.value();
    return this;
  }

  public NestedRecord setValueType(final ValueType valueType) {
    this.valueType = valueType;
    return this;
  }

  public NestedRecord wrap(final NestedRecord nestedRecord) {
    setValueType(nestedRecord.getValueType());
    setIntent(nestedRecord.getIntent());
    setRecordValue(nestedRecord.getRecordValue());
    return this;
  }

  @Override
  protected MsgpackCodec<NestedRecord> codec() {
    return NestedRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<NestedRecord> ops() {
    return NestedRecordOps.INSTANCE;
  }
}
