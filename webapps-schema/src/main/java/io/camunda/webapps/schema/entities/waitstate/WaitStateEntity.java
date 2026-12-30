/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.entities.waitstate;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.camunda.webapps.schema.entities.AbstractExporterEntity;
import io.camunda.webapps.schema.entities.SinceVersion;
import java.time.OffsetDateTime;

/** Represents a single waiting-state element instance stored in the wait-state index. */
public class WaitStateEntity extends AbstractExporterEntity<WaitStateEntity> {

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private Long rootProcessInstanceKey;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private Long processInstanceKey;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private Long elementInstanceKey;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private String elementId;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private String elementType;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private String bpmnProcessId;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private String waitStateType;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private String details;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private String tenantId;

  @SinceVersion(value = "8.10.0", requireDefault = false)
  private Long partitionId;

  @SinceVersion(value = "8.11.0", requireDefault = false)
  private OffsetDateTime startDate;

  /** What the exporter has to write for this entity on the next flush. Not persisted. */
  @JsonIgnore private PendingChange pendingChange;

  public Long getRootProcessInstanceKey() {
    return rootProcessInstanceKey;
  }

  public WaitStateEntity setRootProcessInstanceKey(final Long rootProcessInstanceKey) {
    this.rootProcessInstanceKey = rootProcessInstanceKey;
    return this;
  }

  public Long getProcessInstanceKey() {
    return processInstanceKey;
  }

  public WaitStateEntity setProcessInstanceKey(final Long processInstanceKey) {
    this.processInstanceKey = processInstanceKey;
    return this;
  }

  public Long getElementInstanceKey() {
    return elementInstanceKey;
  }

  public WaitStateEntity setElementInstanceKey(final Long elementInstanceKey) {
    this.elementInstanceKey = elementInstanceKey;
    return this;
  }

  public String getElementId() {
    return elementId;
  }

  public WaitStateEntity setElementId(final String elementId) {
    this.elementId = elementId;
    return this;
  }

  public String getElementType() {
    return elementType;
  }

  public WaitStateEntity setElementType(final String elementType) {
    this.elementType = elementType;
    return this;
  }

  public String getBpmnProcessId() {
    return bpmnProcessId;
  }

  public WaitStateEntity setBpmnProcessId(final String bpmnProcessId) {
    this.bpmnProcessId = bpmnProcessId;
    return this;
  }

  public String getWaitStateType() {
    return waitStateType;
  }

  public WaitStateEntity setWaitStateType(final String waitStateType) {
    this.waitStateType = waitStateType;
    return this;
  }

  public String getDetails() {
    return details;
  }

  public WaitStateEntity setDetails(final String details) {
    this.details = details;
    return this;
  }

  public String getTenantId() {
    return tenantId;
  }

  public WaitStateEntity setTenantId(final String tenantId) {
    this.tenantId = tenantId;
    return this;
  }

  public Long getPartitionId() {
    return partitionId;
  }

  public WaitStateEntity setPartitionId(final Long partitionId) {
    this.partitionId = partitionId;
    return this;
  }

  public OffsetDateTime getStartDate() {
    return startDate;
  }

  public WaitStateEntity setStartDate(final OffsetDateTime startDate) {
    this.startDate = startDate;
    return this;
  }

  public PendingChange getPendingChange() {
    return pendingChange;
  }

  public WaitStateEntity setPendingChange(final PendingChange pendingChange) {
    this.pendingChange = pendingChange;
    return this;
  }

  public enum PendingChange {
    CREATE,
    UPDATE,
    DELETE
  }
}
