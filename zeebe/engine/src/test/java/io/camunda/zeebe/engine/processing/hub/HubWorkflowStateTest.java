/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The orders of lifecycle calls and cycles that a running broker produces only by timing, such as a
 * pause and resume while a cycle is due or running. In each, at most one cycle may be scheduled.
 */
final class HubWorkflowStateTest {

  private final HubWorkflowState workflowState = new HubWorkflowState();

  @Test
  void shouldScheduleACycleWhenProcessingStartsAndTheNextWhenItEnds() {
    // when
    final var scheduled = workflowState.start();

    // then
    assertThat(scheduled).isTrue();
    assertThat(workflowState.startProcessingLoop()).isTrue();
    assertThat(workflowState.isInProcessingLoop()).isTrue();
    assertThat(workflowState.stopProcessingLoop()).isTrue();
    assertThat(workflowState.isInProcessingLoop()).isFalse();
  }

  @Test
  void shouldNotScheduleACycleWhenProcessingStartsTwice() {
    // given
    workflowState.start();

    // when
    final var scheduled = workflowState.start();

    // then
    assertThat(scheduled).isFalse();
  }

  @Test
  void shouldRunTheDueCycleInsteadOfASecondOneWhenProcessingResumesBeforeItRuns() {
    // given a cycle that is due when processing pauses
    workflowState.start();
    workflowState.stop();

    // when
    final var scheduled = workflowState.start();

    // then
    assertThat(scheduled).isFalse();
    assertThat(workflowState.startProcessingLoop()).isTrue();
  }

  @Test
  void shouldSkipACycleThatComesDueAfterProcessingStopped() {
    // given
    workflowState.start();
    workflowState.stop();

    // when
    final var runs = workflowState.startProcessingLoop();

    // then the skipped cycle no longer counts as due, so a start schedules a new one
    assertThat(runs).isFalse();
    assertThat(workflowState.start()).isTrue();
  }

  @Test
  void shouldNotScheduleTheNextCycleWhenProcessingStopsDuringACycle() {
    // given
    workflowState.start();
    workflowState.startProcessingLoop();

    // when
    workflowState.stop();

    // then
    assertThat(workflowState.isInProcessingLoop()).isFalse();
    assertThat(workflowState.stopProcessingLoop()).isFalse();
  }

  @Test
  void shouldScheduleOnlyOneCycleWhenProcessingResumesDuringACycle() {
    // given
    workflowState.start();
    workflowState.startProcessingLoop();
    workflowState.stop();

    // when
    final var scheduledByStart = workflowState.start();
    final var scheduledByCycle = workflowState.stopProcessingLoop();

    // then
    assertThat(scheduledByStart).isTrue();
    assertThat(scheduledByCycle).isFalse();
  }
}
