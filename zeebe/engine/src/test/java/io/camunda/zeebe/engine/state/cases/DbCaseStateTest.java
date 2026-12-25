/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.cases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.state.mutable.MutableCaseState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public class DbCaseStateTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableCaseState caseState;

  @BeforeEach
  public void setup() {
    caseState = processingState.getCaseState();
  }

  @Test
  void shouldCreateCase() {
    // given
    final var caseRecord = newCase(10L, 11L);

    // when
    caseState.createCase(caseRecord);

    // then
    final var stored = caseState.getCaseByProcessInstanceKey(11L);
    assertThat(stored).isNotNull();
    assertThat(stored.getCaseKey()).isEqualTo(10L);
    assertThat(stored.getState()).isEqualTo(CaseLifecycleState.ACTIVE);
    assertThat(stored.getProcessInstanceKey()).isEqualTo(11L);
    assertThat(stored.getProcessDefinitionKey()).isEqualTo(456L);
    assertThat(stored.getBpmnProcessId()).isEqualTo("loan-process");
    assertThat(stored.getTenantId()).isEqualTo("tenant-1");
    assertThat(stored.getBusinessId()).isEmpty();
    assertThat(stored.getTitle()).isEqualTo("Loan for ACME");
    assertThat(stored.getStorageOrdinal()).isEqualTo(7);
  }

  @Test
  void shouldFindCaseByProcessInstanceKey() {
    // given
    caseState.createCase(newCase(20L, 21L));

    // when
    final var byProcessInstanceKey = caseState.getCaseByProcessInstanceKey(21L);

    // then
    assertThat(byProcessInstanceKey).isNotNull();
    assertThat(byProcessInstanceKey.getCaseKey()).isEqualTo(20L);
    assertThat(byProcessInstanceKey.getProcessInstanceKey()).isEqualTo(21L);
  }

  @Test
  void shouldReturnNullForUnknownProcessInstance() {
    // when
    final var stored = caseState.getCaseByProcessInstanceKey(99L);

    // then
    assertThat(stored).isNull();
  }

  @Test
  void shouldGetCaseByKey() {
    // given
    caseState.createCase(newCase(30L, 31L));

    // when
    final var stored = caseState.getCase(30L);

    // then
    assertThat(stored).isNotNull();
    assertThat(stored.getCaseKey()).isEqualTo(30L);
    assertThat(stored.getProcessInstanceKey()).isEqualTo(31L);
  }

  @Test
  void shouldReturnIndependentInstances() {
    // given
    caseState.createCase(newCase(50L, 51L));
    final var first = caseState.getCase(50L);
    final var second = caseState.getCase(50L);

    // when
    first.setBusinessId("changed");

    // then
    assertThat(second).isNotSameAs(first);
    assertThat(second.getBusinessId()).isEmpty();
    assertThat(caseState.getCase(50L).getBusinessId()).isEmpty();
  }

  @Test
  void shouldReturnNullForUnknownCaseKey() {
    // given
    caseState.createCase(newCase(40L, 41L));

    // when
    final var stored = caseState.getCase(41L);

    // then
    assertThat(stored).isNull();
  }

  @Test
  void shouldUpdateCase() {
    // given
    caseState.createCase(newCase(10L, 11L));

    // when
    final var updated = new CaseRecord();
    updated.copyFrom(caseState.getCase(10L));
    updated.setBusinessId("B-1");
    caseState.updateCase(updated);

    // then
    final var stored = caseState.getCase(10L);
    assertThat(stored).isNotNull();
    assertThat(stored.getBusinessId()).isEqualTo("B-1");
    assertThat(stored.getTitle()).isEqualTo("Loan for ACME");
  }

  @Test
  void shouldCreateStage() {
    // given
    final var stage =
        newStage(10L, "review")
            .setName("Review")
            .setState(CaseStageState.NOT_STARTED)
            .setStart(true)
            .setAlternative(true)
            .setNextStageIds(List.of("ship"));

    // when
    caseState.createStage(stage);

    // then
    final var stored = caseState.getStage(10L, "review");
    assertThat(stored).isNotNull();
    assertThat(stored.getCaseKey()).isEqualTo(10L);
    assertThat(stored.getElementId()).isEqualTo("review");
    assertThat(stored.getName()).isEqualTo("Review");
    assertThat(stored.getState()).isEqualTo(CaseStageState.NOT_STARTED);
    assertThat(stored.isStart()).isTrue();
    assertThat(stored.isAlternative()).isTrue();
    assertThat(stored.getNextStageIds()).containsExactly("ship");
    assertThat(stored.getProcessInstanceKey()).isEqualTo(11L);
    assertThat(stored.getProcessDefinitionKey()).isEqualTo(456L);
    assertThat(stored.getBpmnProcessId()).isEqualTo("loan-process");
    assertThat(stored.getTenantId()).isEqualTo("tenant-1");
    assertThat(stored.getStorageOrdinal()).isEqualTo(7);
  }

  @Test
  void shouldKeepStagesOfDifferentCasesApart() {
    // given
    caseState.createStage(newStage(10L, "review").setName("Review of 10"));
    caseState.createStage(newStage(20L, "review").setName("Review of 20"));
    caseState.createStage(newStage(10L, "ship").setName("Ship of 10"));

    // when
    final var first = caseState.getStage(10L, "review");
    final var second = caseState.getStage(20L, "review");
    final var third = caseState.getStage(10L, "ship");

    // then
    assertThat(first).isNotNull();
    assertThat(first.getName()).isEqualTo("Review of 10");
    assertThat(second).isNotNull();
    assertThat(second.getName()).isEqualTo("Review of 20");
    assertThat(third).isNotNull();
    assertThat(third.getName()).isEqualTo("Ship of 10");
  }

  @Test
  void shouldReturnNullForUnknownStage() {
    // given
    caseState.createStage(newStage(10L, "review"));

    // when / then
    assertThat(caseState.getStage(10L, "ship")).isNull();
    assertThat(caseState.getStage(11L, "review")).isNull();
  }

  @Test
  void shouldReturnIndependentStageInstances() {
    // given
    caseState.createStage(newStage(10L, "review").setName("Review"));
    final var first = caseState.getStage(10L, "review");
    final var second = caseState.getStage(10L, "review");

    // when
    first.setName("changed");

    // then
    assertThat(second).isNotSameAs(first);
    assertThat(second.getName()).isEqualTo("Review");
    assertThat(caseState.getStage(10L, "review").getName()).isEqualTo("Review");
  }

  @Test
  void shouldGetAllStagesOfCase() {
    // given
    caseState.createStage(newStage(10L, "review").setName("Review"));
    caseState.createStage(newStage(10L, "ship").setName("Ship"));
    caseState.createStage(newStage(20L, "review").setName("Review of 20"));

    // when
    final var stages = caseState.getStages(10L);

    // then
    assertThat(stages)
        .extracting(CaseStageRecord::getElementId, CaseStageRecord::getName)
        .containsExactlyInAnyOrder(tuple("review", "Review"), tuple("ship", "Ship"));
    assertThat(stages.get(0)).isNotSameAs(stages.get(1));
    stages.get(0).setName("changed");
    assertThat(stages.get(1).getName()).isNotEqualTo("changed");
    assertThat(caseState.getStages(10L))
        .extracting(CaseStageRecord::getName)
        .containsExactlyInAnyOrder("Review", "Ship");
    assertThat(caseState.getStages(99L)).isEmpty();
  }

  @Test
  void shouldDeleteCase() {
    // given
    caseState.createCase(newCase(10L, 11L));
    caseState.createStage(newStage(10L, "review"));
    caseState.createStage(newStage(10L, "decide"));

    // when
    caseState.deleteCase(10L);

    // then
    assertThat(caseState.getCase(10L)).isNull();
    assertThat(caseState.getCaseByProcessInstanceKey(11L)).isNull();
    assertThat(caseState.getStage(10L, "review")).isNull();
    assertThat(caseState.getStage(10L, "decide")).isNull();
  }

  @Test
  void shouldDeleteCaseWithoutStages() {
    // given
    caseState.createCase(newCase(10L, 11L));

    // when
    caseState.deleteCase(10L);

    // then
    assertThat(caseState.getCase(10L)).isNull();
    assertThat(caseState.getCaseByProcessInstanceKey(11L)).isNull();
  }

  @Test
  void shouldKeepOtherCasesWhenDeletingCase() {
    // given
    caseState.createCase(newCase(10L, 20L));
    caseState.createStage(newStage(10L, "review"));
    caseState.createCase(newCase(11L, 21L));
    caseState.createStage(newStage(11L, "review"));

    // when
    caseState.deleteCase(10L);

    // then
    assertThat(caseState.getCase(11L)).isNotNull();
    assertThat(caseState.getCaseByProcessInstanceKey(21L)).isNotNull();
    assertThat(caseState.getStage(11L, "review")).isNotNull();
  }

  @Test
  void shouldUpdateStageState() {
    // given
    caseState.createCase(newCase(10L, 11L));
    caseState.createStage(
        newStage(10L, "review").setName("Review").setState(CaseStageState.NOT_STARTED));

    // when
    caseState.updateStageState(10L, "review", CaseStageState.ACTIVE);

    // then
    final var stored = caseState.getStage(10L, "review");
    assertThat(stored).isNotNull();
    assertThat(stored.getState()).isEqualTo(CaseStageState.ACTIVE);
    assertThat(stored.getName()).isEqualTo("Review");
  }

  @Test
  void shouldUpdateStateOfGivenStageOnly() {
    // given
    caseState.createCase(newCase(10L, 11L));
    caseState.createStage(newStage(10L, "review").setState(CaseStageState.NOT_STARTED));
    caseState.createStage(newStage(10L, "ship").setState(CaseStageState.NOT_STARTED));

    // when
    caseState.updateStageState(10L, "review", CaseStageState.COMPLETED);

    // then
    assertThat(caseState.getStage(10L, "review").getState()).isEqualTo(CaseStageState.COMPLETED);
    assertThat(caseState.getStage(10L, "ship").getState()).isEqualTo(CaseStageState.NOT_STARTED);
  }

  @Test
  void shouldIgnoreStateUpdateOfMissingStage() {
    // given
    caseState.createCase(newCase(10L, 11L));

    // when
    assertThatCode(() -> caseState.updateStageState(10L, "missing", CaseStageState.ACTIVE))
        .doesNotThrowAnyException();

    // then
    assertThat(caseState.getStage(10L, "missing")).isNull();
  }

  @Test
  void shouldUpdateStage() {
    // given
    caseState.createStage(
        newStage(10L, "review")
            .setName("Review")
            .setStart(true)
            .setAlternative(false)
            .setNextStageIds(List.of("approve", "reject"))
            .setState(CaseStageState.NOT_STARTED));

    // when
    caseState.updateStage(
        newStage(10L, "review")
            .setName("Check")
            .setStart(false)
            .setAlternative(true)
            .setNextStageIds(List.of("approve"))
            .setState(CaseStageState.ACTIVE));

    // then
    final var stored = caseState.getStage(10L, "review");
    assertThat(stored).isNotNull();
    assertThat(stored.getName()).isEqualTo("Check");
    assertThat(stored.isStart()).isFalse();
    assertThat(stored.isAlternative()).isTrue();
    assertThat(stored.getNextStageIds()).containsExactly("approve");
    assertThat(stored.getState()).isEqualTo(CaseStageState.ACTIVE);
  }

  @Test
  void shouldDeleteStage() {
    // given
    caseState.createStage(newStage(10L, "review"));
    caseState.createStage(newStage(10L, "approve"));
    caseState.createStage(newStage(20L, "review"));

    // when
    caseState.deleteStage(10L, "review");

    // then
    assertThat(caseState.getStage(10L, "review")).isNull();
    assertThat(caseState.getStage(10L, "approve")).isNotNull();
    assertThat(caseState.getStage(20L, "review")).isNotNull();
  }

  private static CaseStageRecord newStage(final long caseKey, final String elementId) {
    return new CaseStageRecord()
        .setCaseKey(caseKey)
        .setElementId(elementId)
        .setProcessInstanceKey(11L)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process")
        .setTenantId("tenant-1")
        .setStorageOrdinal(7);
  }

  private static CaseRecord newCase(final long caseKey, final long processInstanceKey) {
    return new CaseRecord()
        .setCaseKey(caseKey)
        .setState(CaseLifecycleState.ACTIVE)
        .setProcessInstanceKey(processInstanceKey)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process")
        .setTenantId("tenant-1")
        .setTitle("Loan for ACME")
        .setStorageOrdinal(7);
  }
}
