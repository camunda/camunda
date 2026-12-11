/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.fixtures;

import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.domain.CaseDbModel.CaseDbModelBuilder;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel.CaseStageDbModelBuilder;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import java.util.List;
import java.util.function.Function;

public final class CaseFixtures extends CommonFixtures {

  private CaseFixtures() {}

  public static CaseDbModel createRandomized(
      final Function<CaseDbModelBuilder, CaseDbModelBuilder> builderFunction) {
    final var processInstanceKey = nextKey();
    final var builder =
        new CaseDbModelBuilder()
            .caseKey(nextKey())
            .processInstanceKey(processInstanceKey)
            .rootProcessInstanceKey(processInstanceKey)
            .processDefinitionId("process-" + nextStringId())
            .tenantId("tenant-" + nextStringId())
            .businessId("business-" + RANDOM.nextInt(10000))
            .title("title-" + RANDOM.nextInt(10000))
            .state(randomEnum(CaseState.class))
            .partitionId(RANDOM.nextInt(10000));
    return builderFunction.apply(builder).build();
  }

  public static CaseStageDbModel createRandomizedStage(
      final long caseKey,
      final Function<CaseStageDbModelBuilder, CaseStageDbModelBuilder> builderFunction) {
    final var builder =
        new CaseStageDbModelBuilder()
            .caseKey(caseKey)
            .elementId("stage-" + nextStringId())
            .name("name-" + RANDOM.nextInt(10000))
            .start(RANDOM.nextBoolean())
            .alternative(RANDOM.nextBoolean())
            .state(randomEnum(CaseStageState.class))
            .nextStageIds(List.of());
    return builderFunction.apply(builder).build();
  }

  public static CaseStageDbModel createStage(
      final long caseKey,
      final String elementId,
      final CaseStageState state,
      final String... nextStageIds) {
    return createRandomizedStage(
        caseKey, b -> b.elementId(elementId).state(state).nextStageIds(List.of(nextStageIds)));
  }

  public static CaseDbModel createAndSaveCase(
      final RdbmsWriters rdbmsWriters,
      final Function<CaseDbModelBuilder, CaseDbModelBuilder> builderFunction,
      final CaseStageDbModel... stagesWithoutCaseKey) {
    final var caseModel = createRandomized(builderFunction);
    rdbmsWriters.getCaseWriter().create(caseModel);
    for (final var stage : stagesWithoutCaseKey) {
      rdbmsWriters.getCaseWriter().createStage(withCaseKey(stage, caseModel.caseKey()));
    }
    rdbmsWriters.flush();
    return caseModel;
  }

  public static CaseDbModel createAndSaveCase(
      final RdbmsWriters rdbmsWriters,
      final Function<CaseDbModelBuilder, CaseDbModelBuilder> builderFunction) {
    return createAndSaveCase(rdbmsWriters, builderFunction, new CaseStageDbModel[0]);
  }

  public static CaseStageDbModel withCaseKey(final CaseStageDbModel stage, final long caseKey) {
    return new CaseStageDbModel(
        caseKey,
        stage.elementId(),
        stage.name(),
        stage.start(),
        stage.alternative(),
        stage.state(),
        stage.nextStageIds());
  }
}
