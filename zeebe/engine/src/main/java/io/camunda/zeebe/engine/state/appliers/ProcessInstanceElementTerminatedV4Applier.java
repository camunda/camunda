/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableExecutionCounterState;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;

final class ProcessInstanceElementTerminatedV4Applier
    implements TypedEventApplier<ProcessInstanceIntent, ProcessInstanceRecord> {

  private final ProcessInstanceElementTerminatedV3Applier delegate;
  private final MutableExecutionCounterState executionCounterState;

  ProcessInstanceElementTerminatedV4Applier(
      final ProcessInstanceElementTerminatedV3Applier delegate,
      final MutableExecutionCounterState executionCounterState) {
    this.delegate = delegate;
    this.executionCounterState = executionCounterState;
  }

  @Override
  public void applyState(final long key, final ProcessInstanceRecord value) {
    delegate.applyState(key, value);
    if (value.getBpmnElementType() == BpmnElementType.PROCESS) {
      executionCounterState.removeAll(key);
    }
  }
}
