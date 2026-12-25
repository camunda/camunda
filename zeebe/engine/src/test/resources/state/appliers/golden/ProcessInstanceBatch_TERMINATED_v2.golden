/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;

/**
 * An active multi-instance body terminates its children in a batch only after its completion
 * condition was met. The batch event is applied before the final child termination command runs.
 */
final class ProcessInstanceBatchTerminatedV2Applier
    implements TypedEventApplier<ProcessInstanceBatchIntent, ProcessInstanceBatchRecord> {

  private final MutableElementInstanceState elementInstanceState;

  ProcessInstanceBatchTerminatedV2Applier(final MutableElementInstanceState elementInstanceState) {
    this.elementInstanceState = elementInstanceState;
  }

  @Override
  public void applyState(final long key, final ProcessInstanceBatchRecord value) {
    final var scope = elementInstanceState.getInstance(value.getBatchElementInstanceKey());
    if (scope != null
        && scope.isActive()
        && scope.getValue().getBpmnElementType() == BpmnElementType.MULTI_INSTANCE_BODY
        && scope.getMultiInstanceLoopCounter() == scope.getSuspendedBatchLoopCounter()) {
      scope.setCompletionConditionFulfilled(true);
      elementInstanceState.updateInstance(scope);
    }
  }
}
