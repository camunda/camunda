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
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public class CaseSuspendedApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableCaseState caseState;
  private CaseSuspendedApplier applier;

  @BeforeEach
  public void setup() {
    caseState = processingState.getCaseState();
    applier = new CaseSuspendedApplier(processingState);
  }

  @Test
  void shouldWriteCaseFromEvent() {
    // given
    final long caseKey = 10L;
    final long processInstanceKey = 11L;
    final var caseRecord = newCase(caseKey, processInstanceKey, CaseLifecycleState.ACTIVE);
    caseState.createCase(caseRecord);
    caseRecord.setState(CaseLifecycleState.SUSPENDED);

    // when
    applier.applyState(caseKey, caseRecord);

    // then
    final var stored = caseState.getCaseByProcessInstanceKey(processInstanceKey);
    assertThat(stored).isNotNull();
    assertThat(stored.getState()).isEqualTo(CaseLifecycleState.SUSPENDED);
    assertThat(stored.getCaseKey()).isEqualTo(caseKey);
    assertThat(stored.getTitle()).isEqualTo("Loan for ACME");
    assertThat(stored.getBusinessId()).isEqualTo("B-1");
  }

  private static CaseRecord newCase(
      final long caseKey, final long processInstanceKey, final CaseLifecycleState state) {
    return new CaseRecord()
        .setCaseKey(caseKey)
        .setState(state)
        .setBusinessId("B-1")
        .setProcessInstanceKey(processInstanceKey)
        .setProcessDefinitionKey(456L)
        .setBpmnProcessId("loan-process")
        .setTitle("Loan for ACME");
  }
}
