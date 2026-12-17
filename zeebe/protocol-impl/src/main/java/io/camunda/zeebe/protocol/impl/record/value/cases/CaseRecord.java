/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.cases;

import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class CaseRecord extends MsgpackBufferValue<CaseRecord>
    implements MsgpackRecordValue, CaseRecordValue {
  long caseKey = -1L;
  CaseLifecycleState state = CaseLifecycleState.ACTIVE;
  final RequiredLong processInstanceKey = new RequiredLong();
  final RequiredLong processDefinitionKey = new RequiredLong();
  final RequiredBuffer bpmnProcessId = new RequiredBuffer();
  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  DirectBuffer businessId = Decoding.EMPTY;
  DirectBuffer title = Decoding.EMPTY;
  int storageOrdinal = 0;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public long getCaseKey() {
    return caseKey;
  }

  public CaseRecord setCaseKey(final long caseKey) {
    this.caseKey = caseKey;
    return this;
  }

  @Override
  public CaseLifecycleState getState() {
    return Objects.requireNonNull(state);
  }

  public CaseRecord setState(final CaseLifecycleState state) {
    this.state = state;
    return this;
  }

  @Override
  public long getProcessInstanceKey() {
    return processInstanceKey.get();
  }

  public CaseRecord setProcessInstanceKey(final long processInstanceKey) {
    this.processInstanceKey.set(processInstanceKey);
    return this;
  }

  @Override
  public long getProcessDefinitionKey() {
    return processDefinitionKey.get();
  }

  public CaseRecord setProcessDefinitionKey(final long processDefinitionKey) {
    this.processDefinitionKey.set(processDefinitionKey);
    return this;
  }

  @Override
  public String getBpmnProcessId() {
    return BufferUtil.bufferAsString(bpmnProcessId.get());
  }

  public CaseRecord setBpmnProcessId(final String bpmnProcessId) {
    this.bpmnProcessId.set(BufferUtil.wrapString(bpmnProcessId));
    return this;
  }

  @Override
  public String getTenantId() {
    return BufferUtil.bufferAsString(tenantId);
  }

  public CaseRecord setTenantId(final String tenantId) {
    this.tenantId = BufferUtil.wrapString(tenantId);
    return this;
  }

  @Override
  public String getBusinessId() {
    return BufferUtil.bufferAsString(businessId);
  }

  public CaseRecord setBusinessId(final String businessId) {
    this.businessId = BufferUtil.wrapString(businessId);
    return this;
  }

  @Override
  public String getTitle() {
    return BufferUtil.bufferAsString(title);
  }

  public CaseRecord setTitle(final String title) {
    this.title = BufferUtil.wrapString(title);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinal;
  }

  public CaseRecord setStorageOrdinal(final int storageOrdinal) {
    this.storageOrdinal = storageOrdinal;
    return this;
  }

  @Override
  protected MsgpackCodec<CaseRecord> codec() {
    return CaseRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CaseRecord> ops() {
    return CaseRecordOps.INSTANCE;
  }
}
