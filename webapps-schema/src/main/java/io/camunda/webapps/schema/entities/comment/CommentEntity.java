/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.entities.comment;

import io.camunda.webapps.schema.entities.AbstractExporterEntity;
import io.camunda.webapps.schema.entities.PartitionedEntity;
import io.camunda.webapps.schema.entities.SinceVersion;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import java.time.OffsetDateTime;

/** A comment on a process instance, stored in the comment index. */
public class CommentEntity extends AbstractExporterEntity<CommentEntity>
    implements PartitionedEntity<CommentEntity>, TenantOwned {

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private long key;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private int partitionId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long processInstanceKey;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long rootProcessInstanceKey;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long processDefinitionKey;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String bpmnProcessId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String tenantId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String content;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String creatorId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String creatorType;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private OffsetDateTime creationDate;

  public long getKey() {
    return key;
  }

  public CommentEntity setKey(final long key) {
    this.key = key;
    return this;
  }

  @Override
  public int getPartitionId() {
    return partitionId;
  }

  @Override
  public CommentEntity setPartitionId(final int partitionId) {
    this.partitionId = partitionId;
    return this;
  }

  public Long getProcessInstanceKey() {
    return processInstanceKey;
  }

  public CommentEntity setProcessInstanceKey(final Long processInstanceKey) {
    this.processInstanceKey = processInstanceKey;
    return this;
  }

  public Long getRootProcessInstanceKey() {
    return rootProcessInstanceKey;
  }

  public CommentEntity setRootProcessInstanceKey(final Long rootProcessInstanceKey) {
    this.rootProcessInstanceKey = rootProcessInstanceKey;
    return this;
  }

  public Long getProcessDefinitionKey() {
    return processDefinitionKey;
  }

  public CommentEntity setProcessDefinitionKey(final Long processDefinitionKey) {
    this.processDefinitionKey = processDefinitionKey;
    return this;
  }

  public String getBpmnProcessId() {
    return bpmnProcessId;
  }

  public CommentEntity setBpmnProcessId(final String bpmnProcessId) {
    this.bpmnProcessId = bpmnProcessId;
    return this;
  }

  @Override
  public String getTenantId() {
    return tenantId;
  }

  public CommentEntity setTenantId(final String tenantId) {
    this.tenantId = tenantId;
    return this;
  }

  public String getContent() {
    return content;
  }

  public CommentEntity setContent(final String content) {
    this.content = content;
    return this;
  }

  public String getCreatorId() {
    return creatorId;
  }

  public CommentEntity setCreatorId(final String creatorId) {
    this.creatorId = creatorId;
    return this;
  }

  public String getCreatorType() {
    return creatorType;
  }

  public CommentEntity setCreatorType(final String creatorType) {
    this.creatorType = creatorType;
    return this;
  }

  public OffsetDateTime getCreationDate() {
    return creationDate;
  }

  public CommentEntity setCreationDate(final OffsetDateTime creationDate) {
    this.creationDate = creationDate;
    return this;
  }
}
