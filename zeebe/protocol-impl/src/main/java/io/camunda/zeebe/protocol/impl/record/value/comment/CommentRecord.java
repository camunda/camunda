/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.comment;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.value.CommentRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;

public final class CommentRecord extends UnifiedRecordValue implements CommentRecordValue {

  // Static StringValue keys to avoid memory waste
  private static final StringValue PROCESS_INSTANCE_KEY_KEY = new StringValue("processInstanceKey");
  private static final StringValue ROOT_PROCESS_INSTANCE_KEY_KEY =
      new StringValue("rootProcessInstanceKey");
  private static final StringValue PROCESS_DEFINITION_KEY_KEY =
      new StringValue("processDefinitionKey");
  private static final StringValue BPMN_PROCESS_ID_KEY = new StringValue("bpmnProcessId");
  private static final StringValue TENANT_ID_KEY = new StringValue("tenantId");
  private static final StringValue CONTENT_KEY = new StringValue("content");
  private static final StringValue CREATOR_ID_KEY = new StringValue("creatorId");
  private static final StringValue CREATOR_TYPE_KEY = new StringValue("creatorType");
  private static final StringValue STORAGE_ORDINAL_KEY = new StringValue("storageOrdinal");

  private final LongProperty processInstanceKeyProperty =
      new LongProperty(PROCESS_INSTANCE_KEY_KEY, -1L);
  private final LongProperty rootProcessInstanceKeyProperty =
      new LongProperty(ROOT_PROCESS_INSTANCE_KEY_KEY, -1L);
  private final LongProperty processDefinitionKeyProperty =
      new LongProperty(PROCESS_DEFINITION_KEY_KEY, -1L);
  private final StringProperty bpmnProcessIdProperty = new StringProperty(BPMN_PROCESS_ID_KEY, "");
  private final StringProperty tenantIdProperty =
      new StringProperty(TENANT_ID_KEY, TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  private final StringProperty contentProperty = new StringProperty(CONTENT_KEY, "");
  private final StringProperty creatorIdProperty = new StringProperty(CREATOR_ID_KEY, "");
  private final StringProperty creatorTypeProperty = new StringProperty(CREATOR_TYPE_KEY, "");
  private final IntegerProperty storageOrdinalProperty =
      new IntegerProperty(STORAGE_ORDINAL_KEY, 0);

  public CommentRecord() {
    super(9);
    declareProperty(processInstanceKeyProperty)
        .declareProperty(rootProcessInstanceKeyProperty)
        .declareProperty(processDefinitionKeyProperty)
        .declareProperty(bpmnProcessIdProperty)
        .declareProperty(tenantIdProperty)
        .declareProperty(contentProperty)
        .declareProperty(creatorIdProperty)
        .declareProperty(creatorTypeProperty)
        .declareProperty(storageOrdinalProperty);
  }

  @Override
  public long getProcessInstanceKey() {
    return processInstanceKeyProperty.getValue();
  }

  public CommentRecord setProcessInstanceKey(final long processInstanceKey) {
    processInstanceKeyProperty.setValue(processInstanceKey);
    return this;
  }

  @Override
  public long getRootProcessInstanceKey() {
    return rootProcessInstanceKeyProperty.getValue();
  }

  public CommentRecord setRootProcessInstanceKey(final long rootProcessInstanceKey) {
    rootProcessInstanceKeyProperty.setValue(rootProcessInstanceKey);
    return this;
  }

  @Override
  public long getProcessDefinitionKey() {
    return processDefinitionKeyProperty.getValue();
  }

  public CommentRecord setProcessDefinitionKey(final long processDefinitionKey) {
    processDefinitionKeyProperty.setValue(processDefinitionKey);
    return this;
  }

  @Override
  public String getBpmnProcessId() {
    return bufferAsString(bpmnProcessIdProperty.getValue());
  }

  public CommentRecord setBpmnProcessId(final String bpmnProcessId) {
    bpmnProcessIdProperty.setValue(bpmnProcessId);
    return this;
  }

  @Override
  public String getTenantId() {
    return bufferAsString(tenantIdProperty.getValue());
  }

  public CommentRecord setTenantId(final String tenantId) {
    tenantIdProperty.setValue(tenantId);
    return this;
  }

  @Override
  public String getContent() {
    return bufferAsString(contentProperty.getValue());
  }

  public CommentRecord setContent(final String content) {
    contentProperty.setValue(content);
    return this;
  }

  @Override
  public String getCreatorId() {
    return bufferAsString(creatorIdProperty.getValue());
  }

  public CommentRecord setCreatorId(final String creatorId) {
    creatorIdProperty.setValue(creatorId);
    return this;
  }

  @Override
  public String getCreatorType() {
    return bufferAsString(creatorTypeProperty.getValue());
  }

  public CommentRecord setCreatorType(final String creatorType) {
    creatorTypeProperty.setValue(creatorType);
    return this;
  }

  @Override
  public int getStorageOrdinal() {
    return storageOrdinalProperty.getValue();
  }

  public CommentRecord setStorageOrdinal(final int storageOrdinal) {
    storageOrdinalProperty.setValue(storageOrdinal);
    return this;
  }
}
