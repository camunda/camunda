/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CaseStageEntityTransformerTest {

  private final CaseStageEntityTransformer transformer = new CaseStageEntityTransformer();

  @Test
  void shouldMapTheStoredStage() {
    // given
    final var stored =
        storedStage(io.camunda.webapps.schema.entities.cases.CaseStageState.ACTIVE)
            .setElementId("review")
            .setName("Review")
            .setStart(false)
            .setAlternative(true)
            .setNextStageIds(List.of("approve", "reject"));

    // when
    final var entity = transformer.apply(stored);

    // then
    assertThat(entity)
        .isEqualTo(
            new CaseStageEntity(
                1234L,
                "review",
                "Review",
                false,
                true,
                CaseStageState.ACTIVE,
                List.of("approve", "reject")));
  }

  @ParameterizedTest
  @EnumSource(io.camunda.webapps.schema.entities.cases.CaseStageState.class)
  void shouldMapEveryStoredStageState(
      final io.camunda.webapps.schema.entities.cases.CaseStageState storedState) {
    // when
    final var entity = transformer.apply(storedStage(storedState));

    // then
    assertThat(entity.state())
        .describedAs(
            "The search domain enum must have a value for the stored state %s", storedState)
        .isEqualTo(CaseStageState.valueOf(storedState.name()));
  }

  private static io.camunda.webapps.schema.entities.cases.CaseStageEntity storedStage(
      final io.camunda.webapps.schema.entities.cases.CaseStageState state) {
    return new io.camunda.webapps.schema.entities.cases.CaseStageEntity()
        .setId("1234-stage")
        .setCaseKey(1234L)
        .setElementId("stage")
        .setName("Stage")
        .setNextStageIds(List.of())
        .setState(state)
        .setJoin(new CaseJoinRelation("stage", 1234L));
  }
}
