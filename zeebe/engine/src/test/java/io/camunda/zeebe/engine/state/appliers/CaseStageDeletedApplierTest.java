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
public class CaseStageDeletedApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableCaseState caseState;
  private CaseStageDeletedApplier applier;

  @BeforeEach
  public void setup() {
    caseState = processingState.getCaseState();
    applier = new CaseStageDeletedApplier(processingState);
  }

  @Test
  void shouldDeleteGivenStageOnly() {
    // given
    final long caseKey = 10L;
    caseState.createStage(newStage(caseKey, "review"));
    caseState.createStage(newStage(caseKey, "approve"));

    // when
    applier.applyState(caseKey, newStage(caseKey, "review"));

    // then
    assertThat(caseState.getStage(caseKey, "review")).isNull();
    assertThat(caseState.getStage(caseKey, "approve")).isNotNull();
  }

  private static CaseStageRecord newStage(final long caseKey, final String elementId) {
    return new CaseStageRecord()
        .setCaseKey(caseKey)
        .setElementId(elementId)
        .setName(elementId)
        .setState(CaseStageState.NOT_STARTED)
        .setProcessInstanceKey(11L)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process");
  }
}
