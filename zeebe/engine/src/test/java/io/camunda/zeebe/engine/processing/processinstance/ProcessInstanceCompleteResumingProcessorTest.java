/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.processing.cases.CaseBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.AsyncRequestState;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.SuspensionState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.util.MockTypedRecord;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

public final class ProcessInstanceCompleteResumingProcessorTest {

  private static final long PROCESS_INSTANCE_KEY = 100L;

  private ElementInstanceState elementInstanceState;
  private SuspensionState suspensionState;
  private StateWriter stateWriter;
  private TypedRejectionWriter rejectionWriter;
  private SuspensionMetrics suspensionMetrics;
  private CaseBehavior caseBehavior;
  private ProcessInstanceCompleteResumingProcessor processor;

  @BeforeEach
  void setUp() {
    elementInstanceState = mock(ElementInstanceState.class);
    suspensionState = mock(SuspensionState.class);
    stateWriter = mock(StateWriter.class);
    rejectionWriter = mock(TypedRejectionWriter.class);
    suspensionMetrics = mock(SuspensionMetrics.class);
    caseBehavior = mock(CaseBehavior.class);

    final var writers = mock(Writers.class);
    when(writers.state()).thenReturn(stateWriter);
    when(writers.rejection()).thenReturn(rejectionWriter);

    processor =
        new ProcessInstanceCompleteResumingProcessor(
            elementInstanceState,
            suspensionState,
            mock(AsyncRequestState.class),
            writers,
            suspensionMetrics,
            caseBehavior);

    // default: the common case of an active instance still marked RESUMING
    when(suspensionState.getSuspensionState(PROCESS_INSTANCE_KEY))
        .thenReturn(SuspensionState.State.RESUMING);
  }

  @Test
  void shouldWriteResumedWhenInstanceExistsAndMarkerIsResuming() {
    // given
    final var record = new ProcessInstanceRecord().setProcessInstanceKey(PROCESS_INSTANCE_KEY);
    seedActiveInstance(record);

    // when
    processor.processRecord(continueResumingCommand());

    // then
    verify(stateWriter)
        .appendFollowUpEvent(
            eq(PROCESS_INSTANCE_KEY), eq(ProcessInstanceIntent.RESUMED), eq(record));
    verify(caseBehavior).resumeCase(PROCESS_INSTANCE_KEY);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());
  }

  @Test
  void shouldRejectWhenInstanceCancelledMidDrain() {
    // given - no element instance seeded; getInstance returns null

    // when
    processor.processRecord(continueResumingCommand());

    // then
    verify(stateWriter, never()).appendFollowUpEvent(anyLong(), any(), any());
    verify(caseBehavior, never()).resumeCase(anyLong());
    verify(rejectionWriter).appendRejection(any(), eq(RejectionType.INVALID_STATE), any());
  }

  @Test
  void shouldRejectWhenMarkerIsNoLongerResuming() {
    // given - a concurrent chain already finalized this instance
    seedActiveInstance(new ProcessInstanceRecord().setProcessInstanceKey(PROCESS_INSTANCE_KEY));
    when(suspensionState.getSuspensionState(PROCESS_INSTANCE_KEY)).thenReturn(null);

    // when
    processor.processRecord(continueResumingCommand());

    // then
    verify(stateWriter, never()).appendFollowUpEvent(anyLong(), any(), any());
    verify(caseBehavior, never()).resumeCase(anyLong());
    final var reasonCaptor = ArgumentCaptor.forClass(String.class);
    verify(rejectionWriter)
        .appendRejection(any(), eq(RejectionType.INVALID_STATE), reasonCaptor.capture());
    assertThat(reasonCaptor.getValue()).contains("no longer RESUMING");
  }

  @Test
  void shouldRejectWhenElementIsTerminating() {
    // given
    seedActiveInstance(
        new ProcessInstanceRecord().setProcessInstanceKey(PROCESS_INSTANCE_KEY),
        ProcessInstanceIntent.ELEMENT_TERMINATING);

    // when
    processor.processRecord(continueResumingCommand());

    // then
    verify(stateWriter, never()).appendFollowUpEvent(anyLong(), any(), any());
    verify(caseBehavior, never()).resumeCase(anyLong());
    verify(rejectionWriter).appendRejection(any(), eq(RejectionType.INVALID_STATE), any());
  }

  @Test
  void shouldRejectWhenElementIsCompleting() {
    // given
    seedActiveInstance(
        new ProcessInstanceRecord().setProcessInstanceKey(PROCESS_INSTANCE_KEY),
        ProcessInstanceIntent.ELEMENT_COMPLETING);

    // when
    processor.processRecord(continueResumingCommand());

    // then
    verify(stateWriter, never()).appendFollowUpEvent(anyLong(), any(), any());
    verify(caseBehavior, never()).resumeCase(anyLong());
    verify(rejectionWriter).appendRejection(any(), eq(RejectionType.INVALID_STATE), any());
  }

  private void seedActiveInstance(final ProcessInstanceRecord record) {
    seedActiveInstance(record, ProcessInstanceIntent.ELEMENT_ACTIVATED);
  }

  private void seedActiveInstance(
      final ProcessInstanceRecord record, final ProcessInstanceIntent state) {
    final var elementInstance = mock(ElementInstance.class);
    when(elementInstance.getValue()).thenReturn(record);
    when(elementInstance.getState()).thenReturn(state);
    when(elementInstanceState.getInstance(PROCESS_INSTANCE_KEY)).thenReturn(elementInstance);
  }

  private MockTypedRecord<ProcessInstanceRecord> continueResumingCommand() {
    return new MockTypedRecord<>(
        PROCESS_INSTANCE_KEY,
        new RecordMetadata(),
        new ProcessInstanceRecord().setProcessInstanceKey(PROCESS_INSTANCE_KEY));
  }
}
