/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.stream.api.CommandResponseWriter;
import io.camunda.zeebe.stream.impl.metrics.ProcessingMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class SideEffectRunnerTest {

  @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

  private static final String TRACEPARENT =
      "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

  // Jobs the runner hands to the actor, run manually to control when each of them executes
  private final Queue<Runnable> actorJobs = new ArrayDeque<>();
  private SideEffectRunner runner;

  @BeforeEach
  void setUp() {
    OTEL.clearSpans();
    final var actor = mock(ActorControl.class);
    doAnswer(
            invocation -> {
              actorJobs.add(invocation.getArgument(0));
              return null;
            })
        .when(actor)
        .run(any(Runnable.class));
    doAnswer(
            invocation -> {
              actorJobs.add(invocation.getArgument(0));
              return null;
            })
        .when(actor)
        .submit(any(Runnable.class));
    runner =
        new SideEffectRunner(
            1,
            actor,
            new ProcessingMetrics(new SimpleMeterRegistry()),
            mock(CommandResponseWriter.class),
            10,
            () -> {});
  }

  @Test
  void shouldEndAwaitCommitOnCommitEvenIfSideEffectExecutionIsStillQueued() {
    // given
    final var trace = startTrace(5);
    runner.addSideEffects(5, List.of(), List.of(), () -> {}, trace);
    assertThat(actorJobs).isEmpty();

    // when - the commit notification job runs, but the side effect job it submits has not run yet
    runner.onCommittedPosition(5);
    final var commitJob = actorJobs.poll();
    commitJob.run();

    // then
    assertThat(actorJobs).as("side effect execution is still queued").hasSize(1);
    assertThat(endedStage(ProcessingTrace.STAGE_AWAIT_COMMIT)).isNotNull();
    assertThat(OTEL.getSpans())
        .as("request span stays open until responses are handed off")
        .noneMatch(span -> span.getName().startsWith(ProcessingTrace.SPAN_NAME_PREFIX));

    // when
    actorJobs.poll().run();

    // then
    assertThat(OTEL.getSpans())
        .anyMatch(span -> span.getName().startsWith(ProcessingTrace.SPAN_NAME_PREFIX));
  }

  @Test
  void shouldNotEndAwaitCommitBeforeItsPositionIsCommitted() {
    // given
    final var trace = startTrace(5);
    runner.addSideEffects(5, List.of(), List.of(), () -> {}, trace);

    // when - only an earlier position is committed
    runner.onCommittedPosition(4);
    actorJobs.poll().run();

    // then
    assertThat(endedStage(ProcessingTrace.STAGE_AWAIT_COMMIT)).isNull();
  }

  @Test
  void shouldEndAwaitCommitImmediatelyIfPositionWasAlreadyCommitted() {
    // given
    runner.onCommittedPosition(10);
    actorJobs.poll().run();
    final var trace = startTrace(5);

    // when
    runner.addSideEffects(5, List.of(), List.of(), () -> {}, trace);

    // then
    assertThat(endedStage(ProcessingTrace.STAGE_AWAIT_COMMIT)).isNotNull();
  }

  @Test
  void shouldFailAwaitCommitOnCloseInsteadOfEndingItAsCommitted() {
    // given
    final var trace = startTrace(5);
    runner.addSideEffects(5, List.of(), List.of(), () -> {}, trace);

    // when
    runner.close();
    runner.onCommittedPosition(5);
    actorJobs.poll().run();

    // then - the stage was ended by the abort, as failed
    final var stage = endedStage(ProcessingTrace.STAGE_AWAIT_COMMIT);
    assertThat(stage).isNotNull();
    assertThat(stage.getStatus().getStatusCode())
        .isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
  }

  @Test
  void shouldNotFailWhenSubmittedSideEffectsRunAfterClose() {
    // given - committed, so the execution job is captured but has not run yet
    final var trace = startTrace(5);
    runner.addSideEffects(5, List.of(), List.of(), () -> {}, trace);
    runner.onCommittedPosition(5);
    actorJobs.poll().run();
    assertThat(actorJobs).hasSize(1);

    // when
    runner.close();
    final var executeJob = actorJobs.poll();

    // then
    assertThatCode(executeJob::run).doesNotThrowAnyException();
    final var requestSpans =
        OTEL.getSpans().stream()
            .filter(span -> span.getName().startsWith(ProcessingTrace.SPAN_NAME_PREFIX))
            .toList();
    assertThat(requestSpans).hasSize(1);
    assertThat(requestSpans.getFirst().getStatus().getStatusCode())
        .isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
  }

  private ProcessingTrace startTrace(final long position) {
    final var metadata =
        new RecordMetadata()
            .recordType(RecordType.COMMAND)
            .valueType(ValueType.PROCESS_INSTANCE)
            .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
            .traceContext(TRACEPARENT);
    final var trace =
        ProcessingTrace.tryStart(
            OTEL.getOpenTelemetry().getTracer("test"),
            new PartitionId("default", 1),
            metadata,
            position,
            1L,
            0L);
    assertThat(trace).isNotNull();
    trace.awaitCommit();
    return trace;
  }

  private SpanData endedStage(final String name) {
    return OTEL.getSpans().stream()
        .filter(span -> span.getName().equals(name))
        .findFirst()
        .orElse(null);
  }
}
