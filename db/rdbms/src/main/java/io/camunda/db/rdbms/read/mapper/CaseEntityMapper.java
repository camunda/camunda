/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.read.mapper;

import static io.camunda.db.rdbms.read.NullSafeStrings.nullToEmpty;

import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import java.util.List;

public class CaseEntityMapper {

  public static CaseEntity toEntity(
      final CaseDbModel dbModel, final List<CaseStageDbModel> stages) {
    if (dbModel == null) {
      return null;
    }
    return new CaseEntity(
        dbModel.caseKey(),
        dbModel.processInstanceKey(),
        nullToEmpty(dbModel.processDefinitionId()),
        nullToEmpty(dbModel.tenantId()),
        dbModel.businessId(),
        dbModel.title(),
        dbModel.state(),
        stages.stream().map(CaseEntityMapper::toStageEntity).toList());
  }

  private static CaseStageEntity toStageEntity(final CaseStageDbModel stage) {
    return new CaseStageEntity(
        stage.caseKey(),
        nullToEmpty(stage.elementId()),
        nullToEmpty(stage.name()),
        stage.start(),
        stage.alternative(),
        stage.state(),
        stage.nextStageIds());
  }
}
