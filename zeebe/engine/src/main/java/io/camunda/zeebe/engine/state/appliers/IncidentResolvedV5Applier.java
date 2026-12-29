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

final class IncidentResolvedV5Applier implements TypedEventApplier<IncidentIntent, IncidentRecord> {

  private final IncidentResolvedV4Applier previous;
  private final MutableIncidentState incidentState;

  IncidentResolvedV5Applier(
      final MutableIncidentState incidentState,
      final MutableJobState jobState,
      final MutableElementInstanceState elementInstanceState) {
    previous = new IncidentResolvedV4Applier(incidentState, jobState, elementInstanceState);
    this.incidentState = incidentState;
  }

  @Override
  public void applyState(final long incidentKey, final IncidentRecord value) {
    incidentState.unindexLoopDetectionIncident(incidentKey);
    previous.applyState(incidentKey, value);
  }
}
