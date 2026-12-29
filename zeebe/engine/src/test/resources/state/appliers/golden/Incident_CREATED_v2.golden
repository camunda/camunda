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
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableExecutionCounterState;
import io.camunda.zeebe.engine.state.mutable.MutableIncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableJobState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;

/**
 * Adds {@code SECRET_RESOLUTION_ERROR} handling on top of {@link IncidentCreatedApplier} (v1). A
 * job whose secret injection fails during batch activation (see {@code
 * JobBatchActivateProcessor#raiseIncidentJobSecretInjectionFailed}) was never parked for background
 * resolution (contrast {@code SecretReferenceResolutionRequestedApplier#parkWaitingJob}) - it is
 * still sitting in the activatable index. Parking it here the same way stops every subsequent poll
 * from re-attempting the same failing injection and raising another incident, and lets {@link
 * IncidentResolvedV4Applier} reactivate it via {@code makeActivatableAfterSecretResolution} when
 * this incident resolves - that method only reactivates a job parked in {@code
 * State#WAITING_FOR_SECRET_RESOLUTION}, so parking must go through {@link
 * MutableJobState#parkForSecretResolution} rather than a plain index removal. For a job that was
 * already parked by the other producer of this same error type ({@code
 * SecretReferenceBatchCreateIncidentsProcessor}), parking again is a no-op.
 */
final class IncidentCreatedV2Applier implements TypedEventApplier<IncidentIntent, IncidentRecord> {

  private final MutableIncidentState incidentState;
  private final MutableJobState jobState;
  private final MutableElementInstanceState elementInstanceState;
  private final MutableExecutionCounterState counters;

  IncidentCreatedV2Applier(final MutableProcessingState state) {
    incidentState = state.getIncidentState();
    jobState = state.getJobState();
    elementInstanceState = state.getElementInstanceState();
    counters = state.getExecutionCounterState();
  }

  @Override
  public void applyState(final long incidentKey, final IncidentRecord value) {
    incidentState.createIncident(incidentKey, value);

    if (value.getErrorType() == ErrorType.EXECUTION_LIMIT_EXCEEDED) {
      final var element =
          requireNonNull(
              elementInstanceState.getInstance(value.getElementInstanceKey()),
              "An execution limit incident requires an active element instance");
      final var kind =
          requireNonNull(ExecutionCounterKind.of(element.getValue().getBpmnElementType()));
      counters.markBreach(value.getProcessInstanceKey(), kind, value.getElementIdBuffer());
      final var body = elementInstanceState.getInstance(element.getValue().getFlowScopeKey());
      if (body != null && body.isMultiInstanceBodyOf(element.getValue())) {
        body.blockChild();
        elementInstanceState.updateInstance(body);
      }
      return;
    }

    final long jobKey = value.getJobKey();
    if (jobKey == -1) {
      return;
    }

    if (ErrorType.MESSAGE_SIZE_EXCEEDED == value.getErrorType()) {
      final var jobRecord = jobState.getJob(jobKey);
      jobState.disable(jobKey, jobRecord);
    } else if (ErrorType.SECRET_RESOLUTION_ERROR == value.getErrorType()) {
      final var jobRecord = jobState.getJob(jobKey);
      jobState.parkForSecretResolution(jobKey, jobRecord);
    }
  }
}
