/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableExecutionCounterState;
import io.camunda.zeebe.engine.state.mutable.MutableIncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;

final class IncidentMigratedV2Applier implements TypedEventApplier<IncidentIntent, IncidentRecord> {

  private final MutableIncidentState incidents;
  private final ElementInstanceState elements;
  private final MutableExecutionCounterState counters;

  IncidentMigratedV2Applier(final MutableProcessingState state) {
    incidents = state.getIncidentState();
    elements = state.getElementInstanceState();
    counters = state.getExecutionCounterState();
  }

  @Override
  public void applyState(final long key, final IncidentRecord value) {
    if (value.getErrorType() != ErrorType.EXECUTION_LIMIT_EXCEEDED) {
      incidents.migrateIncident(key, value);
      return;
    }

    // The state lookup can overwrite the incident record supplied by live migration.
    final var migrated = new IncidentRecord();
    migrated.copyFrom(value);
    final var oldIncident = requireNonNull(incidents.getIncidentRecord(key));
    final var element = requireNonNull(elements.getInstance(migrated.getElementInstanceKey()));
    final var kind =
        requireNonNull(ExecutionCounterKind.of(element.getValue().getBpmnElementType()));
    counters.moveBreach(
        migrated.getProcessInstanceKey(),
        kind,
        oldIncident.getElementIdBuffer(),
        migrated.getElementIdBuffer());
    incidents.migrateIncident(key, migrated);
  }
}
