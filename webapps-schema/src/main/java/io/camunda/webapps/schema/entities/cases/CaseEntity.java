/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.entities.cases;

import io.camunda.webapps.schema.entities.AbstractExporterEntity;
import io.camunda.webapps.schema.entities.PartitionedEntity;
import io.camunda.webapps.schema.entities.SinceVersion;

/**
 * One case, stored in the {@code case} index as the parent of its {@link CaseStageEntity stages}.
 */
public class CaseEntity extends AbstractExporterEntity<CaseEntity>
    implements PartitionedEntity<CaseEntity> {

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long caseKey;

  // the root process instance of the case
  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long processInstanceKey;

  // the same as the process instance key, used by the cleanup
  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long rootProcessInstanceKey;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String processDefinitionId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String tenantId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private int partitionId;

  // absent when the case has none
  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String businessId;

  // absent when the case has none
  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String title;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private CaseState state;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private CaseJoinRelation join;

  public Long getCaseKey() {
    return caseKey;
  }

  public CaseEntity setCaseKey(final Long caseKey) {
    this.caseKey = caseKey;
    return this;
  }

  public Long getProcessInstanceKey() {
    return processInstanceKey;
  }

  public CaseEntity setProcessInstanceKey(final Long processInstanceKey) {
    this.processInstanceKey = processInstanceKey;
    return this;
  }

  public Long getRootProcessInstanceKey() {
    return rootProcessInstanceKey;
  }

  public CaseEntity setRootProcessInstanceKey(final Long rootProcessInstanceKey) {
    this.rootProcessInstanceKey = rootProcessInstanceKey;
    return this;
  }

  public String getProcessDefinitionId() {
    return processDefinitionId;
  }

  public CaseEntity setProcessDefinitionId(final String processDefinitionId) {
    this.processDefinitionId = processDefinitionId;
    return this;
  }

  public String getTenantId() {
    return tenantId;
  }

  public CaseEntity setTenantId(final String tenantId) {
    this.tenantId = tenantId;
    return this;
  }

  @Override
  public int getPartitionId() {
    return partitionId;
  }

  @Override
  public CaseEntity setPartitionId(final int partitionId) {
    this.partitionId = partitionId;
    return this;
  }

  public String getBusinessId() {
    return businessId;
  }

  public CaseEntity setBusinessId(final String businessId) {
    this.businessId = businessId;
    return this;
  }

  public String getTitle() {
    return title;
  }

  public CaseEntity setTitle(final String title) {
    this.title = title;
    return this;
  }

  public CaseState getState() {
    return state;
  }

  public CaseEntity setState(final CaseState state) {
    this.state = state;
    return this;
  }

  public CaseJoinRelation getJoin() {
    return join;
  }

  public CaseEntity setJoin(final CaseJoinRelation join) {
    this.join = join;
    return this;
  }
}
