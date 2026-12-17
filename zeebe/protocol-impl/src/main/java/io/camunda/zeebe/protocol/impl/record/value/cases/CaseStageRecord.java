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
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class CaseStageRecord extends MsgpackBufferValue<CaseStageRecord>
    implements MsgpackRecordValue, CaseStageRecordValue {

  long caseKey = -1L;
  final RequiredBuffer elementId = new RequiredBuffer();
  DirectBuffer name = Decoding.EMPTY;
  CaseStageState state = CaseStageState.NOT_STARTED;
  boolean start = false;
  boolean alternative = false;
  final List<DirectBuffer> nextStageIds = new ArrayList<>();
  final RequiredLong processInstanceKey = new RequiredLong();
  final RequiredLong processDefinitionKey = new RequiredLong();
  final RequiredBuffer bpmnProcessId = new RequiredBuffer();
  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  int storageOrdinal = 0;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public long getCaseKey() {
    return caseKey;
  }

  public CaseStageRecord setCaseKey(final long caseKey) {
    this.caseKey = caseKey;
    return this;
  }

  @Override
  public String getElementId() {
    return BufferUtil.bufferAsString(elementId.get());
  }

  public CaseStageRecord setElementId(final String elementId) {
    this.elementId.set(BufferUtil.wrapString(elementId));
    return this;
  }

  @Override
  public String getName() {
    return BufferUtil.bufferAsString(name);
  }

  public CaseStageRecord setName(final String name) {
    this.name = BufferUtil.wrapString(name);
    return this;
  }

  @Override
  public CaseStageState getState() {
    return Objects.requireNonNull(state);
  }

  public CaseStageRecord setState(final CaseStageState state) {
    this.state = state;
    return this;
  }

  @Override
  public boolean isStart() {
    return start;
  }

  public CaseStageRecord setStart(final boolean start) {
    this.start = start;
    return this;
  }

  @Override
  public boolean isAlternative() {
    return alternative;
  }

  public CaseStageRecord setAlternative(final boolean alternative) {
    this.alternative = alternative;
    return this;
  }

  @Override
  public List<String> getNextStageIds() {
    return nextStageIds.stream().map(BufferUtil::bufferAsString).toList();
  }

  public CaseStageRecord setNextStageIds(final List<String> nextStageIds) {
    this.nextStageIds.clear();
    nextStageIds.forEach(id -> this.nextStageIds.add(BufferUtil.wrapString(id)));
    return this;
  }

  @Override
  public long getProcessInstanceKey() {
    return processInstanceKey.get();
  }

  public CaseStageRecord setProcessInstanceKey(final long processInstanceKey) {
    this.processInstanceKey.set(processInstanceKey);
    return this;
  }

  @Override
  public long getProcessDefinitionKey() {
    return processDefinitionKey.get();
  }

  public CaseStageRecord setProcessDefinitionKey(final long processDefinitionKey) {
    this.processDefinitionKey.set(processDefinitionKey);
    return this;
  }

  @Override
  public String getBpmnProcessId() {
    return BufferUtil.bufferAsString(bpmnProcessId.get());
  }

  public CaseStageRecord setBpmnProcessId(final String bpmnProcessId) {
    this.bpmnProcessId.set(BufferUtil.wrapString(bpmnProcessId));
    return this;
  }

  @Override
  public String getTenantId() {
    return BufferUtil.bufferAsString(tenantId);
  }

  public CaseStageRecord setTenantId(final String tenantId) {
    this.tenantId = BufferUtil.wrapString(tenantId);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinal;
  }

  public CaseStageRecord setStorageOrdinal(final int storageOrdinal) {
    this.storageOrdinal = storageOrdinal;
    return this;
  }

  @Override
  protected MsgpackCodec<CaseStageRecord> codec() {
    return CaseStageRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CaseStageRecord> ops() {
    return CaseStageRecordOps.INSTANCE;
  }
}
