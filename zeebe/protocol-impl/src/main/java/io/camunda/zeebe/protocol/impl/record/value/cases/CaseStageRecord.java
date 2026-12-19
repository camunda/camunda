/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.cases;

import static io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord.BPMN_PROCESS_ID_KEY;
import static io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord.PROCESS_DEFINITION_KEY_KEY;
import static io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord.PROCESS_INSTANCE_KEY_KEY;
import static io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord.STORAGE_ORDINAL_KEY;
import static io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord.TENANT_ID_KEY;

import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.BooleanProperty;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.MutableStorageOrdinal;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.List;
import java.util.Objects;
import java.util.stream.StreamSupport;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class CaseStageRecord extends UnifiedRecordValue
    implements CaseStageRecordValue, MutableStorageOrdinal {

  private final LongProperty caseKeyProp = new LongProperty("caseKey", -1L);
  private final StringProperty elementIdProp = new StringProperty("elementId");
  private final StringProperty nameProp = new StringProperty("name", "");
  private final EnumProperty<CaseStageState> stateProp =
      new EnumProperty<>("state", CaseStageState.class, CaseStageState.NOT_STARTED);
  private final BooleanProperty startProp = new BooleanProperty("start", false);
  private final BooleanProperty alternativeProp = new BooleanProperty("alternative", false);
  private final ArrayProperty<StringValue> nextStageIdsProp =
      new ArrayProperty<>("nextStageIds", StringValue::new);
  private final LongProperty processInstanceKeyProp = new LongProperty(PROCESS_INSTANCE_KEY_KEY);
  private final LongProperty processDefinitionKeyProp =
      new LongProperty(PROCESS_DEFINITION_KEY_KEY);
  private final StringProperty bpmnProcessIdProp = new StringProperty(BPMN_PROCESS_ID_KEY);
  private final StringProperty tenantIdProp =
      new StringProperty(TENANT_ID_KEY, TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  private final IntegerProperty storageOrdinalProp = new IntegerProperty(STORAGE_ORDINAL_KEY, 0);

  public CaseStageRecord() {
    super(12);
    declareProperty(caseKeyProp)
        .declareProperty(elementIdProp)
        .declareProperty(nameProp)
        .declareProperty(stateProp)
        .declareProperty(startProp)
        .declareProperty(alternativeProp)
        .declareProperty(nextStageIdsProp)
        .declareProperty(processInstanceKeyProp)
        .declareProperty(processDefinitionKeyProp)
        .declareProperty(bpmnProcessIdProp)
        .declareProperty(tenantIdProp)
        .declareProperty(storageOrdinalProp);
  }

  @Override
  public long getCaseKey() {
    return caseKeyProp.getValue();
  }

  public CaseStageRecord setCaseKey(final long caseKey) {
    caseKeyProp.setValue(caseKey);
    return this;
  }

  @Override
  public String getElementId() {
    return BufferUtil.bufferAsString(elementIdProp.getValue());
  }

  public CaseStageRecord setElementId(final String elementId) {
    elementIdProp.setValue(elementId);
    return this;
  }

  @Override
  public String getName() {
    return BufferUtil.bufferAsString(nameProp.getValue());
  }

  public CaseStageRecord setName(final String name) {
    nameProp.setValue(name);
    return this;
  }

  @Override
  public CaseStageState getState() {
    return Objects.requireNonNull(stateProp.getValue());
  }

  public CaseStageRecord setState(final CaseStageState state) {
    stateProp.setValue(state);
    return this;
  }

  @Override
  public boolean isStart() {
    return startProp.getValue();
  }

  public CaseStageRecord setStart(final boolean start) {
    startProp.setValue(start);
    return this;
  }

  @Override
  public boolean isAlternative() {
    return alternativeProp.getValue();
  }

  public CaseStageRecord setAlternative(final boolean alternative) {
    alternativeProp.setValue(alternative);
    return this;
  }

  @Override
  public List<String> getNextStageIds() {
    return StreamSupport.stream(nextStageIdsProp.spliterator(), false)
        .map(StringValue::getValue)
        .map(BufferUtil::bufferAsString)
        .toList();
  }

  public CaseStageRecord setNextStageIds(final List<String> nextStageIds) {
    nextStageIdsProp.reset();
    nextStageIds.forEach(
        nextStageId -> nextStageIdsProp.add().wrap(BufferUtil.wrapString(nextStageId)));
    return this;
  }

  @Override
  public long getProcessInstanceKey() {
    return processInstanceKeyProp.getValue();
  }

  public CaseStageRecord setProcessInstanceKey(final long processInstanceKey) {
    processInstanceKeyProp.setValue(processInstanceKey);
    return this;
  }

  @Override
  public long getProcessDefinitionKey() {
    return processDefinitionKeyProp.getValue();
  }

  public CaseStageRecord setProcessDefinitionKey(final long processDefinitionKey) {
    processDefinitionKeyProp.setValue(processDefinitionKey);
    return this;
  }

  @Override
  public String getBpmnProcessId() {
    return BufferUtil.bufferAsString(bpmnProcessIdProp.getValue());
  }

  public CaseStageRecord setBpmnProcessId(final String bpmnProcessId) {
    bpmnProcessIdProp.setValue(bpmnProcessId);
    return this;
  }

  @Override
  public String getTenantId() {
    return BufferUtil.bufferAsString(tenantIdProp.getValue());
  }

  public CaseStageRecord setTenantId(final String tenantId) {
    tenantIdProp.setValue(tenantId);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinalProp.getValue();
  }

  @Override
  public CaseStageRecord setStorageOrdinal(final int storageOrdinal) {
    storageOrdinalProp.setValue(storageOrdinal);
    return this;
  }
}
