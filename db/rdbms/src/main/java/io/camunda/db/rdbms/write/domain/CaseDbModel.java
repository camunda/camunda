/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.domain;

import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.util.ObjectBuilder;

public record CaseDbModel(
    Long caseKey,
    Long processInstanceKey,
    Long rootProcessInstanceKey,
    String processDefinitionId,
    String tenantId,
    String businessId,
    String title,
    CaseState state,
    int partitionId) {

  public static class CaseDbModelBuilder implements ObjectBuilder<CaseDbModel> {

    private Long caseKey;
    private Long processInstanceKey;
    private Long rootProcessInstanceKey;
    private String processDefinitionId;
    private String tenantId;
    private String businessId;
    private String title;
    private CaseState state;
    private int partitionId;

    public CaseDbModelBuilder() {}

    public CaseDbModelBuilder caseKey(final Long caseKey) {
      this.caseKey = caseKey;
      return this;
    }

    public CaseDbModelBuilder processInstanceKey(final Long processInstanceKey) {
      this.processInstanceKey = processInstanceKey;
      return this;
    }

    public CaseDbModelBuilder rootProcessInstanceKey(final Long rootProcessInstanceKey) {
      this.rootProcessInstanceKey = rootProcessInstanceKey;
      return this;
    }

    public CaseDbModelBuilder processDefinitionId(final String processDefinitionId) {
      this.processDefinitionId = processDefinitionId;
      return this;
    }

    public CaseDbModelBuilder tenantId(final String tenantId) {
      this.tenantId = tenantId;
      return this;
    }

    public CaseDbModelBuilder businessId(final String businessId) {
      this.businessId = businessId;
      return this;
    }

    public CaseDbModelBuilder title(final String title) {
      this.title = title;
      return this;
    }

    public CaseDbModelBuilder state(final CaseState state) {
      this.state = state;
      return this;
    }

    public CaseDbModelBuilder partitionId(final int partitionId) {
      this.partitionId = partitionId;
      return this;
    }

    @Override
    public CaseDbModel build() {
      return new CaseDbModel(
          caseKey,
          processInstanceKey,
          rootProcessInstanceKey,
          processDefinitionId,
          tenantId,
          businessId,
          title,
          state,
          partitionId);
    }
  }
}
