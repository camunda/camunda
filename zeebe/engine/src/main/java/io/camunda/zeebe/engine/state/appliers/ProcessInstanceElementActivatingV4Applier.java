/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableExecutionCounterState;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;

final class ProcessInstanceElementActivatingV4Applier
    implements TypedEventApplier<ProcessInstanceIntent, ProcessInstanceRecord> {

  private final ProcessInstanceElementActivatingV3Applier delegate;
  private final MutableExecutionCounterState executionCounterState;
  private final MutableElementInstanceState elementInstanceState;

  ProcessInstanceElementActivatingV4Applier(
      final ProcessInstanceElementActivatingV3Applier delegate,
      final MutableExecutionCounterState executionCounterState,
      final MutableElementInstanceState elementInstanceState) {
    this.delegate = delegate;
    this.executionCounterState = executionCounterState;
    this.elementInstanceState = elementInstanceState;
  }

  @Override
  public void applyState(final long elementInstanceKey, final ProcessInstanceRecord value) {
    delegate.applyState(elementInstanceKey, value);
    if (value.getFlowScopeKey() > 0) {
      final var parent = elementInstanceState.getInstance(value.getFlowScopeKey());
      if (parent != null
          && parent.getValue().getBpmnElementType() == BpmnElementType.MULTI_INSTANCE_BODY
          && parent.getValue().getElementIdBuffer().equals(value.getElementIdBuffer())
          && parent.getReservedChildren() > 0) {
        parent.consumeChildReservation();
        elementInstanceState.updateInstance(parent);
      }
    }
    final var kind = ExecutionCounterKind.of(value.getBpmnElementType());
    if (kind != null) {
      executionCounterState.increment(
          value.getProcessInstanceKey(), kind, value.getElementIdBuffer());
    }
  }
}
