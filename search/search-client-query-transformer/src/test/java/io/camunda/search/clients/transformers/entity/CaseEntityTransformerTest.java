/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CaseEntityTransformerTest {

  private final CaseEntityTransformer transformer = new CaseEntityTransformer();

  @Test
  void shouldMapTheStoredCaseWithoutStages() {
    // given the stages are separate documents, so the case document has none
    final var stored = storedCase(io.camunda.webapps.schema.entities.cases.CaseState.SUSPENDED);

    // when
    final var entity = transformer.apply(stored);

    // then
    assertThat(entity.caseKey()).isEqualTo(1234L);
    assertThat(entity.processInstanceKey()).isEqualTo(5678L);
    assertThat(entity.processDefinitionId()).isEqualTo("claimProcess");
    assertThat(entity.tenantId()).isEqualTo("tenant-a");
    assertThat(entity.businessId()).isEqualTo("claim-42");
    assertThat(entity.title()).isEqualTo("Claim of Jane");
    assertThat(entity.state()).isEqualTo(CaseState.SUSPENDED);
    assertThat(entity.stages()).isEmpty();
  }

  @Test
  void shouldMapACaseWithoutBusinessIdAndTitle() {
    // given
    final var stored =
        storedCase(io.camunda.webapps.schema.entities.cases.CaseState.ACTIVE)
            .setBusinessId(null)
            .setTitle(null);

    // when
    final var entity = transformer.apply(stored);

    // then
    assertThat(entity.businessId()).isNull();
    assertThat(entity.title()).isNull();
  }

  @ParameterizedTest
  @EnumSource(io.camunda.webapps.schema.entities.cases.CaseState.class)
  void shouldMapEveryStoredState(
      final io.camunda.webapps.schema.entities.cases.CaseState storedState) {
    // when
    final var entity = transformer.apply(storedCase(storedState));

    // then
    assertThat(entity.state())
        .describedAs(
            "The search domain enum must have a value for the stored state %s", storedState)
        .isEqualTo(CaseState.valueOf(storedState.name()));
  }

  private static CaseEntity storedCase(
      final io.camunda.webapps.schema.entities.cases.CaseState state) {
    return new CaseEntity()
        .setId("1234")
        .setCaseKey(1234L)
        .setProcessInstanceKey(5678L)
        .setRootProcessInstanceKey(5678L)
        .setProcessDefinitionId("claimProcess")
        .setTenantId("tenant-a")
        .setBusinessId("claim-42")
        .setTitle("Claim of Jane")
        .setState(state)
        .setJoin(new CaseJoinRelation("case"));
  }
}
