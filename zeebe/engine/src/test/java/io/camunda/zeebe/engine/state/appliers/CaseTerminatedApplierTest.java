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
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public class CaseTerminatedApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableCaseState caseState;
  private CaseTerminatedApplier applier;

  @BeforeEach
  public void setup() {
    caseState = processingState.getCaseState();
    applier = new CaseTerminatedApplier(processingState);
  }

  @Test
  void shouldRemoveCaseIndexEntryAndStages() {
    // given
    final long caseKey = 10L;
    final long processInstanceKey = 11L;
    caseState.createCase(newCase(caseKey, processInstanceKey));
    caseState.createStage(newStage(caseKey, "review"));
    caseState.createStage(newStage(caseKey, "decide"));

    // when
    applier.applyState(
        caseKey, newCase(caseKey, processInstanceKey).setState(CaseLifecycleState.TERMINATED));

    // then
    assertThat(caseState.getCase(caseKey)).isNull();
    assertThat(caseState.getCaseByProcessInstanceKey(processInstanceKey)).isNull();
    assertThat(caseState.getStage(caseKey, "review")).isNull();
    assertThat(caseState.getStage(caseKey, "decide")).isNull();
  }

  @Test
  void shouldKeepOtherCases() {
    // given
    caseState.createCase(newCase(10L, 20L));
    caseState.createStage(newStage(10L, "review"));
    caseState.createCase(newCase(11L, 21L));
    caseState.createStage(newStage(11L, "review"));

    // when
    applier.applyState(10L, newCase(10L, 20L).setState(CaseLifecycleState.TERMINATED));

    // then
    assertThat(caseState.getCase(11L)).isNotNull();
    assertThat(caseState.getCaseByProcessInstanceKey(21L)).isNotNull();
    assertThat(caseState.getStage(11L, "review")).isNotNull();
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

  private static CaseStageRecord newStage(final long caseKey, final String elementId) {
    return new CaseStageRecord()
        .setCaseKey(caseKey)
        .setElementId(elementId)
        .setState(CaseStageState.NOT_STARTED)
        .setProcessInstanceKey(11L)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process")
        .setTenantId("tenant-1")
        .setStorageOrdinal(7);
  }
}
