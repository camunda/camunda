/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import io.camunda.search.clients.transformers.ServiceTransformer;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseState;
import java.util.List;

public class CaseEntityTransformer
    implements ServiceTransformer<io.camunda.webapps.schema.entities.cases.CaseEntity, CaseEntity> {

  /**
   * The stages are separate documents in the index, so they are not part of the case document. The
   * reader adds them where the result needs them.
   */
  @Override
  public CaseEntity apply(final io.camunda.webapps.schema.entities.cases.CaseEntity source) {
    return new CaseEntity(
        source.getCaseKey(),
        source.getProcessInstanceKey(),
        source.getProcessDefinitionId(),
        source.getTenantId(),
        source.getBusinessId(),
        source.getTitle(),
        CaseState.valueOf(source.getState().name()),
        List.of());
  }
}
