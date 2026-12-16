/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableCaseState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import org.jspecify.annotations.NullMarked;

/** Sets the state of a terminated stage of a case. */
@NullMarked
final class CaseStageTerminatedApplier
    implements TypedEventApplier<CaseStageIntent, CaseStageRecord> {

  private final MutableCaseState caseState;

  CaseStageTerminatedApplier(final MutableProcessingState processingState) {
    caseState = processingState.getCaseState();
  }

  @Override
  public void applyState(final long key, final CaseStageRecord value) {
    caseState.updateStageState(value.getCaseKey(), value.getElementId(), value.getState());
  }
}
