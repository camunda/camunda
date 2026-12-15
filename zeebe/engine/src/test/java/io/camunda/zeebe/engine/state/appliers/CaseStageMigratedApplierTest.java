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
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public class CaseStageMigratedApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableCaseState caseState;
  private CaseStageMigratedApplier applier;

  @BeforeEach
  public void setup() {
    caseState = processingState.getCaseState();
    applier = new CaseStageMigratedApplier(processingState);
  }

  @Test
  void shouldOverwriteStoredStage() {
    // given
    final long caseKey = 10L;
    caseState.createStage(
        newStage(caseKey, "review")
            .setName("Review")
            .setStart(true)
            .setAlternative(false)
            .setNextStageIds(List.of("approve", "reject"))
            .setState(CaseStageState.NOT_STARTED));

    // when
    applier.applyState(
        caseKey,
        newStage(caseKey, "review")
            .setName("Check")
            .setStart(false)
            .setAlternative(true)
            .setNextStageIds(List.of("approve"))
            .setState(CaseStageState.ACTIVE)
            .setProcessDefinitionKey(789L)
            .setBpmnProcessId("loan-process-v2"));

    // then
    final var stored = caseState.getStage(caseKey, "review");
    assertThat(stored).isNotNull();
    assertThat(stored.getName()).isEqualTo("Check");
    assertThat(stored.isStart()).isFalse();
    assertThat(stored.isAlternative()).isTrue();
    assertThat(stored.getNextStageIds()).containsExactly("approve");
    assertThat(stored.getState()).isEqualTo(CaseStageState.ACTIVE);
    assertThat(stored.getProcessDefinitionKey()).isEqualTo(789L);
    assertThat(stored.getBpmnProcessId()).isEqualTo("loan-process-v2");
  }

  private static CaseStageRecord newStage(final long caseKey, final String elementId) {
    return new CaseStageRecord()
        .setCaseKey(caseKey)
        .setElementId(elementId)
        .setProcessInstanceKey(11L)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process");
  }
}
