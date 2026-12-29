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
import io.camunda.zeebe.engine.state.mutable.MutableIncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableJobState;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;

final class IncidentCreatedV3Applier implements TypedEventApplier<IncidentIntent, IncidentRecord> {

  private final IncidentCreatedV2Applier previous;
  private final MutableIncidentState incidentState;
  private final MutableElementInstanceState elementInstanceState;

  IncidentCreatedV3Applier(
      final MutableIncidentState incidentState,
      final MutableJobState jobState,
      final MutableElementInstanceState elementInstanceState) {
    previous = new IncidentCreatedV2Applier(incidentState, jobState);
    this.incidentState = incidentState;
    this.elementInstanceState = elementInstanceState;
  }

  @Override
  public void applyState(final long incidentKey, final IncidentRecord value) {
    previous.applyState(incidentKey, value);
    if (incidentState.indexLoopDetectionIncident(value)) {
      final var instance = elementInstanceState.getInstance(value.getElementInstanceKey());
      if (instance != null
          && instance.getValue().getBpmnElementType() == BpmnElementType.MULTI_INSTANCE_BODY) {
        elementInstanceState.recordEmptyMultiInstanceBodyBreach(
            value.getProcessInstanceKey(), value.getElementIdBuffer());
      } else {
        elementInstanceState.recordElementActivationBreach(
            value.getProcessInstanceKey(), value.getElementIdBuffer());
      }
    }
  }
}
