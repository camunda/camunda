/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import io.camunda.search.clients.transformers.ServiceTransformer;
import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import io.camunda.search.entities.CaseEntity.CaseStageState;

public class CaseStageEntityTransformer
    implements ServiceTransformer<
        io.camunda.webapps.schema.entities.cases.CaseStageEntity, CaseStageEntity> {

  @Override
  public CaseStageEntity apply(
      final io.camunda.webapps.schema.entities.cases.CaseStageEntity source) {
    return new CaseStageEntity(
        source.getCaseKey(),
        source.getElementId(),
        source.getName(),
        source.isStart(),
        source.isAlternative(),
        CaseStageState.valueOf(source.getState().name()),
        source.getNextStageIds());
  }
}
