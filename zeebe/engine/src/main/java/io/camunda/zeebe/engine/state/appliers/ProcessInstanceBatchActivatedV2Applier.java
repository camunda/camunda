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

/**
 * Marks the multi-instance body's child-activation batch as suspended when the batch ended early on
 * a loop-detection incident, i.e. when the event's index reports children it left unactivated.
 */
final class ProcessInstanceBatchActivatedV2Applier
    implements TypedEventApplier<ProcessInstanceBatchIntent, ProcessInstanceBatchRecord> {

  private final MutableElementInstanceState elementInstanceState;

  ProcessInstanceBatchActivatedV2Applier(final MutableElementInstanceState elementInstanceState) {
    this.elementInstanceState = elementInstanceState;
  }

  @Override
  public void applyState(final long key, final ProcessInstanceBatchRecord value) {
    if (value.getIndex() <= 0) {
      return;
    }

    final var multiInstanceBody =
        elementInstanceState.getInstance(value.getBatchElementInstanceKey());
    if (multiInstanceBody == null) {
      return;
    }

    multiInstanceBody.setSuspendedBatchLoopCounter(multiInstanceBody.getMultiInstanceLoopCounter());
    elementInstanceState.updateInstance(multiInstanceBody);
  }
}
