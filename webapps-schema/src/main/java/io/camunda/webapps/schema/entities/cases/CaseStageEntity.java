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
import java.util.List;

/**
 * One stage of a case, stored in the {@code case} index as a child of the case document. It is
 * written as a whole by every stage record, so it holds the latest state of the stage.
 */
public class CaseStageEntity extends AbstractExporterEntity<CaseStageEntity>
    implements PartitionedEntity<CaseStageEntity> {

  // the key of the case this stage belongs to, also the parent of the join and the routing
  @SinceVersion(value = "8.11.0", requireDefault = false)
  private Long caseKey;

  // the id of the BPMN element that models the stage, identifies the stage within its case
  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String elementId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private String name;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private boolean start;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private boolean alternative;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private CaseStageState state;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private List<String> nextStageIds;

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

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private CaseJoinRelation join;

  public Long getCaseKey() {
    return caseKey;
  }

  public CaseStageEntity setCaseKey(final Long caseKey) {
    this.caseKey = caseKey;
    return this;
  }

  public String getElementId() {
    return elementId;
  }

  public CaseStageEntity setElementId(final String elementId) {
    this.elementId = elementId;
    return this;
  }

  public String getName() {
    return name;
  }

  public CaseStageEntity setName(final String name) {
    this.name = name;
    return this;
  }

  public boolean isStart() {
    return start;
  }

  public CaseStageEntity setStart(final boolean start) {
    this.start = start;
    return this;
  }

  public boolean isAlternative() {
    return alternative;
  }

  public CaseStageEntity setAlternative(final boolean alternative) {
    this.alternative = alternative;
    return this;
  }

  public CaseStageState getState() {
    return state;
  }

  public CaseStageEntity setState(final CaseStageState state) {
    this.state = state;
    return this;
  }

  public List<String> getNextStageIds() {
    return nextStageIds;
  }

  public CaseStageEntity setNextStageIds(final List<String> nextStageIds) {
    this.nextStageIds = nextStageIds;
    return this;
  }

  public Long getProcessInstanceKey() {
    return processInstanceKey;
  }

  public CaseStageEntity setProcessInstanceKey(final Long processInstanceKey) {
    this.processInstanceKey = processInstanceKey;
    return this;
  }

  public Long getRootProcessInstanceKey() {
    return rootProcessInstanceKey;
  }

  public CaseStageEntity setRootProcessInstanceKey(final Long rootProcessInstanceKey) {
    this.rootProcessInstanceKey = rootProcessInstanceKey;
    return this;
  }

  public String getProcessDefinitionId() {
    return processDefinitionId;
  }

  public CaseStageEntity setProcessDefinitionId(final String processDefinitionId) {
    this.processDefinitionId = processDefinitionId;
    return this;
  }

  public String getTenantId() {
    return tenantId;
  }

  public CaseStageEntity setTenantId(final String tenantId) {
    this.tenantId = tenantId;
    return this;
  }

  @Override
  public int getPartitionId() {
    return partitionId;
  }

  @Override
  public CaseStageEntity setPartitionId(final int partitionId) {
    this.partitionId = partitionId;
    return this;
  }

  public CaseJoinRelation getJoin() {
    return join;
  }

  public CaseStageEntity setJoin(final CaseJoinRelation join) {
    this.join = join;
    return this;
  }
}
