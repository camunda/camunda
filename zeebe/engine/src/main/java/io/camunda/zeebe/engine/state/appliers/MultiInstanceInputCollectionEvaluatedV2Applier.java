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
import io.camunda.zeebe.engine.state.mutable.MutableMultiInstanceState;
import io.camunda.zeebe.protocol.impl.record.value.multiinstance.MultiInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.MultiInstanceIntent;

final class MultiInstanceInputCollectionEvaluatedV2Applier
    implements TypedEventApplier<MultiInstanceIntent, MultiInstanceRecord> {

  private final MutableMultiInstanceState multiInstanceState;
  private final MutableElementInstanceState elementInstanceState;

  MultiInstanceInputCollectionEvaluatedV2Applier(
      final MutableMultiInstanceState multiInstanceState,
      final MutableElementInstanceState elementInstanceState) {
    this.multiInstanceState = multiInstanceState;
    this.elementInstanceState = elementInstanceState;
  }

  @Override
  public void applyState(final long multiInstanceBodyKey, final MultiInstanceRecord value) {
    final var inputCollection = value.getInputCollectionBuffers();
    multiInstanceState.upsertInputCollection(multiInstanceBodyKey, inputCollection);
    elementInstanceState.updateInstance(
        multiInstanceBodyKey, body -> body.setMultiInstanceInputSize(inputCollection.size()));
  }
}
