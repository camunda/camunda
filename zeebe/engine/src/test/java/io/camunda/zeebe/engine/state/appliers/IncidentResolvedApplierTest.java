/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.job.JobThrowErrorProcessor;
import io.camunda.zeebe.engine.state.immutable.JobState.State;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableIncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableJobState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public class IncidentResolvedApplierTest {

  private MutableProcessingState processingState;
  private MutableIncidentState incidentState;
  private MutableJobState jobStateMock;
  private MutableElementInstanceState elementInstanceStateMock;
  private IncidentResolvedV3Applier applier;

  @BeforeEach
  public void setup() {
    jobStateMock = mock(MutableJobState.class);
    incidentState = processingState.getIncidentState();
    elementInstanceStateMock = mock(MutableElementInstanceState.class);
    applier = new IncidentResolvedV3Applier(incidentState, jobStateMock, elementInstanceStateMock);
  }

  @Test
  void shouldRevertJobElementIdOnIncidentResolution() {
    // given
    final var incidentKey = 1L;
    final var jobKey = 2L;
    final var elementInstanceKey = 3L;
    final var elementId = "elementId";
    final var incidentRecord =
        new IncidentRecord()
            .setErrorType(ErrorType.UNHANDLED_ERROR_EVENT)
            .setJobKey(jobKey)
            .setElementId(BufferUtil.wrapString(elementId));

    final var job =
        new JobRecord()
            .setElementInstanceKey(elementInstanceKey)
            .setElementId(JobThrowErrorProcessor.NO_CATCH_EVENT_FOUND);
    when(jobStateMock.getState(jobKey)).thenReturn(State.ERROR_THROWN);
    when(jobStateMock.getJob(jobKey)).thenReturn(job);

    // when
    applier.applyState(incidentKey, incidentRecord);

    // then
    assertThat(job.getElementId()).isEqualTo(elementId);
  }

  @Test
  void shouldMakeJobActivatableByPriorityOnIncidentResolutionV4() {
    // given
    final var incidentKey = 1L;
    final var jobKey = 2L;
    final var priority = 7;
    final var incidentRecord =
        new IncidentRecord()
            .setErrorType(ErrorType.UNHANDLED_ERROR_EVENT)
            .setJobKey(jobKey)
            .setElementId(BufferUtil.wrapString("elementId"));

    final var job =
        new JobRecord()
            .setType("test")
            .setPriority(priority)
            .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
            .setElementId("elementId");
    when(jobStateMock.getState(jobKey)).thenReturn(State.FAILED);
    when(jobStateMock.getJob(jobKey)).thenReturn(job);

    final var v4Applier =
        new IncidentResolvedV4Applier(
            incidentState,
            jobStateMock,
            elementInstanceStateMock,
            processingState.getExecutionCounterState());

    // when
    v4Applier.applyState(incidentKey, incidentRecord);

    // then
    verify(jobStateMock).updateJobRecord(jobKey, job);
    verify(jobStateMock).updateJobState(jobKey, State.ACTIVATABLE);
    verify(jobStateMock).removeJobDeadline(jobKey, job.getDeadline());
    verify(jobStateMock)
        .makeJobActivatableByPriority(
            job.getTypeBuffer(), jobKey, job.getTenantId(), job.getPriority());
  }

  @Test
  void shouldMakeParkedJobActivatableWhenSecretResolutionIncidentIsResolvedV4() {
    // given - a job parked for secret resolution is not FAILED or ERROR_THROWN, so the regular
    //         resolution path does not apply to it
    final var incidentKey = 1L;
    final var jobKey = 2L;
    final var incidentRecord =
        new IncidentRecord()
            .setErrorType(ErrorType.SECRET_RESOLUTION_ERROR)
            .setJobKey(jobKey)
            .setElementId(BufferUtil.wrapString("elementId"));

    final var v4Applier =
        new IncidentResolvedV4Applier(
            incidentState,
            jobStateMock,
            elementInstanceStateMock,
            processingState.getExecutionCounterState());

    // when
    v4Applier.applyState(incidentKey, incidentRecord);

    // then - the reactivation is delegated to job state, which reactivates the job only if it is
    //        still waiting; the regular resolution path is not taken
    verify(jobStateMock).makeActivatableAfterSecretResolution(jobKey);
    verify(jobStateMock, never()).updateJobState(anyLong(), any());
  }

  @Test
  void shouldNotReactivateJobOfNonSecretIncidentWhenResolvedV4() {
    // given - an incident that is not about secret resolution, raised for a job that is neither
    //         FAILED nor ERROR_THROWN
    final var incidentKey = 1L;
    final var jobKey = 2L;
    final var incidentRecord =
        new IncidentRecord()
            .setErrorType(ErrorType.IO_MAPPING_ERROR)
            .setJobKey(jobKey)
            .setElementId(BufferUtil.wrapString("elementId"));
    when(jobStateMock.getState(jobKey)).thenReturn(State.WAITING_FOR_SECRET_RESOLUTION);

    final var v4Applier =
        new IncidentResolvedV4Applier(
            incidentState,
            jobStateMock,
            elementInstanceStateMock,
            processingState.getExecutionCounterState());

    // when
    v4Applier.applyState(incidentKey, incidentRecord);

    // then - the secret resolution reactivation is reserved for secret resolution incidents
    verify(jobStateMock, never()).makeActivatableAfterSecretResolution(anyLong());
    verify(jobStateMock, never()).updateJobState(anyLong(), any());
  }

  @Test
  void shouldRevertJobElementIdOnIncidentResolutionWhenIncidentContainsWrongElementId() {
    // given
    final var incidentKey = 1L;
    final var jobKey = 2L;
    final var elementInstanceKey = 3L;
    final var oldElementId = JobThrowErrorProcessor.NO_CATCH_EVENT_FOUND;
    final var newElementId = "elementId";
    final var incidentRecord =
        new IncidentRecord()
            .setErrorType(ErrorType.UNHANDLED_ERROR_EVENT)
            .setJobKey(jobKey)
            .setElementId(BufferUtil.wrapString(oldElementId));

    final var job =
        new JobRecord().setElementInstanceKey(elementInstanceKey).setElementId(oldElementId);
    when(jobStateMock.getState(jobKey)).thenReturn(State.ERROR_THROWN);
    when(jobStateMock.getJob(jobKey)).thenReturn(job);

    final var elementInstance = new ElementInstance();
    elementInstance.getValue().setElementId(newElementId);
    when(elementInstanceStateMock.getInstance(elementInstanceKey)).thenReturn(elementInstance);

    // when
    applier.applyState(incidentKey, incidentRecord);

    // then
    assertThat(job.getElementId()).isEqualTo(newElementId);
  }
}
