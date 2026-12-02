/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutableCaseState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public class CaseStageCreatedApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableCaseState caseState;
  private CaseStageCreatedApplier applier;

  @BeforeEach
  public void setup() {
    caseState = processingState.getCaseState();
    applier = new CaseStageCreatedApplier(processingState);
  }

  @Test
  void shouldStoreStageUnderItsCaseAndElementId() {
    // given
    final long caseKey = 10L;
    final var record = newStage(caseKey, "review", "Review").setProcessInstanceKey(11L);

    // when
    applier.applyState(caseKey, record);

    // then
    final var stored = caseState.getStage(caseKey, "review");
    assertThat(stored).isNotNull();
    assertThat(stored.getCaseKey()).isEqualTo(caseKey);
    assertThat(stored.getElementId()).isEqualTo("review");
    assertThat(stored.getName()).isEqualTo("Review");
    assertThat(stored.getState()).isEqualTo(CaseStageState.NOT_STARTED);
    assertThat(stored.getProcessInstanceKey()).isEqualTo(11L);
    assertThat(stored.getBpmnProcessId()).isEqualTo("loan-process");
  }

  @Test
  void shouldStoreStagesOfTheSameCaseSeparately() {
    // given
    final long caseKey = 10L;

    // when
    applier.applyState(caseKey, newStage(caseKey, "review", "Review"));
    applier.applyState(caseKey, newStage(caseKey, "ship", "Ship"));

    // then
    assertThat(caseState.getStage(caseKey, "review")).extracting("name").isEqualTo("Review");
    assertThat(caseState.getStage(caseKey, "ship")).extracting("name").isEqualTo("Ship");
  }

  private static CaseStageRecord newStage(
      final long caseKey, final String elementId, final String name) {
    return new CaseStageRecord()
        .setCaseKey(caseKey)
        .setElementId(elementId)
        .setName(name)
        .setState(CaseStageState.NOT_STARTED)
        .setProcessInstanceKey(11L)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process");
  }
}
