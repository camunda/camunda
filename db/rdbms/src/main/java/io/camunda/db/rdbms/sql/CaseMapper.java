/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.sql;

import io.camunda.db.rdbms.read.domain.CaseDbQuery;
import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface CaseMapper extends ProcessInstanceDependantMapper {

  void insert(CaseDbModel caseDbModel);

  void updateState(CaseStateDto dto);

  void updateBusinessId(CaseBusinessIdDto dto);

  void insertStage(CaseStageDbModel stage);

  void insertStageNext(CaseStageDbModel stage);

  void updateStageState(CaseStageStateDto dto);

  void updateProcessDefinitionId(CaseProcessDefinitionIdDto dto);

  void updateStage(CaseStageDbModel stage);

  void deleteStageNext(CaseStageKeyDto dto);

  void deleteStage(CaseStageKeyDto dto);

  Long count(CaseDbQuery query);

  List<CaseDbModel> search(CaseDbQuery query);

  CaseDbModel findOne(Long caseKey);

  List<CaseStageDbModel> findStages(@Param("caseKeys") List<Long> caseKeys);

  record CaseStateDto(Long caseKey, CaseState state) {}

  record CaseBusinessIdDto(Long caseKey, String businessId) {}

  record CaseStageStateDto(Long caseKey, String elementId, CaseStageState state) {}

  record CaseProcessDefinitionIdDto(Long caseKey, String processDefinitionId) {}

  record CaseStageKeyDto(Long caseKey, String elementId) {}
}
