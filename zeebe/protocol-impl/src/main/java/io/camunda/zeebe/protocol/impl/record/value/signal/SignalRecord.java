/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.signal;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.msgpack.value.DocumentValue;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.value.SignalRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class SignalRecord extends MsgpackBufferValue<SignalRecord>
    implements MsgpackRecordValue, SignalRecordValue {

  final RequiredBuffer signalName = new RequiredBuffer();

  @Document final UnsafeBuffer variables = new UnsafeBuffer(DocumentValue.EMPTY_DOCUMENT);

  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  final UnknownProperties unknownProperties = new UnknownProperties();

  public void wrap(final SignalRecord record) {
    setSignalName(record.getSignalNameBuffer())
        .setVariables(record.getVariablesBuffer())
        .setTenantId(record.getTenantId());
  }

  @Override
  public String getSignalName() {
    return bufferAsString(signalName.get());
  }

  public SignalRecord setSignalName(final String signalName) {
    this.signalName.set(BufferUtil.wrapString(signalName));
    return this;
  }

  public SignalRecord setSignalName(final DirectBuffer signalName) {
    this.signalName.set(signalName);
    return this;
  }

  @JsonIgnore
  public DirectBuffer getSignalNameBuffer() {
    return signalName.get();
  }

  @Override
  public Map<String, Object> getVariables() {
    return MsgPackConverter.convertToMap(variables);
  }

  public SignalRecord setVariables(final DirectBuffer variables) {
    this.variables.wrap(DocumentValue.normalize(variables));
    return this;
  }

  @JsonIgnore
  public DirectBuffer getVariablesBuffer() {
    return variables;
  }

  @Override
  public String getTenantId() {
    return bufferAsString(tenantId);
  }

  public SignalRecord setTenantId(final String tenantId) {
    this.tenantId = BufferUtil.wrapString(tenantId);
    return this;
  }

  @Override
  protected MsgpackCodec<SignalRecord> codec() {
    return SignalRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<SignalRecord> ops() {
    return SignalRecordOps.INSTANCE;
  }
}
