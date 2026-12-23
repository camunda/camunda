/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.processinstance;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.encoding.EmbeddedRecordValues;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.value.BufferedCommandRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.agrona.DirectBuffer;

@MsgpackObject
public final class BufferedCommandRecord extends MsgpackBufferValue<BufferedCommandRecord>
    implements MsgpackRecordValue, BufferedCommandRecordValue {
  long processInstanceKey = -1;
  long processDefinitionKey = -1;
  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  long commandKey = -1;
  ValueType valueType = ValueType.NULL_VAL;
  int intent = Intent.NULL_VAL;

  @Raw(map = true)
  DirectBuffer commandValue = EmbeddedRecordValues.EMPTY_MAP;

  int storageOrdinal = 0;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public long getProcessInstanceKey() {
    return processInstanceKey;
  }

  public BufferedCommandRecord setProcessInstanceKey(final long processInstanceKey) {
    this.processInstanceKey = processInstanceKey;
    return this;
  }

  @Override
  public long getProcessDefinitionKey() {
    return processDefinitionKey;
  }

  public BufferedCommandRecord setProcessDefinitionKey(final long processDefinitionKey) {
    this.processDefinitionKey = processDefinitionKey;
    return this;
  }

  @Override
  public String getTenantId() {
    return bufferAsString(tenantId);
  }

  public BufferedCommandRecord setTenantId(final String tenantId) {
    this.tenantId = BufferUtil.wrapString(tenantId);
    return this;
  }

  @Override
  public long getCommandKey() {
    return commandKey;
  }

  public BufferedCommandRecord setCommandKey(final long commandKey) {
    this.commandKey = commandKey;
    return this;
  }

  @Override
  public ValueType getValueType() {
    return valueType;
  }

  public BufferedCommandRecord setValueType(final ValueType valueType) {
    this.valueType = valueType;
    return this;
  }

  @Override
  public Intent getIntent() {
    final int intentValue = intent;
    if (intentValue < 0 || intentValue > Short.MAX_VALUE) {
      throw new IllegalStateException(
          String.format(
              "Expected to read the intent, but its persisted value '%d' is not a short integer",
              intentValue));
    }
    return Intent.fromProtocolValue(getValueType(), (short) intentValue);
  }

  public BufferedCommandRecord setIntent(final Intent intent) {
    this.intent = intent.value();
    return this;
  }

  @Override
  public MsgpackRecordValue getCommandValue() {
    return EmbeddedRecordValues.decode(valueType, commandValue);
  }

  public BufferedCommandRecord setCommandValue(final MsgpackRecordValue commandValue) {
    this.commandValue = EmbeddedRecordValues.encode(commandValue);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinal;
  }

  public BufferedCommandRecord setStorageOrdinal(final int storageOrdinal) {
    this.storageOrdinal = storageOrdinal;
    return this;
  }

  @Override
  protected MsgpackCodec<BufferedCommandRecord> codec() {
    return BufferedCommandRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<BufferedCommandRecord> ops() {
    return BufferedCommandRecordOps.INSTANCE;
  }
}
