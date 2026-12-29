/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.executionlimit;

import static io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind.ELEMENT;
import static io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind.MULTI_INSTANCE_BODY;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
class DbExecutionCounterStateTest {

  private MutableProcessingState processingState;

  @Test
  void shouldCountEachElementAndKindWithinOneProcessInstance() {
    // given
    final var counters = processingState.getExecutionCounterState();
    final var task = wrapString("task");
    assertThat(counters.get(1, ELEMENT, task)).isEqualTo(ActivationCount.EMPTY);

    // when
    counters.increment(1, ELEMENT, task);
    final var firstCount = counters.get(1, ELEMENT, task);
    counters.increment(1, ELEMENT, task);
    counters.increment(1, MULTI_INSTANCE_BODY, task);

    // then
    assertThat(firstCount.count()).isEqualTo(1);
    assertThat(counters.get(1, ELEMENT, task).count()).isEqualTo(2);
    assertThat(counters.get(1, MULTI_INSTANCE_BODY, task).count()).isEqualTo(1);
    assertThat(counters.get(1, ELEMENT, wrapString("other"))).isEqualTo(ActivationCount.EMPTY);
    assertThat(counters.get(2, ELEMENT, task)).isEqualTo(ActivationCount.EMPTY);
  }

  @Test
  void shouldRemoveOnlyTheFinishedProcessInstancesCounters() {
    // given
    final var counters = processingState.getExecutionCounterState();
    final var first = wrapString("first");
    final var second = wrapString("second");
    counters.increment(1, ELEMENT, first);
    counters.increment(1, ELEMENT, second);
    counters.increment(1, MULTI_INSTANCE_BODY, first);
    counters.increment(2, ELEMENT, first);

    // when
    counters.removeAll(1);

    // then
    assertThat(counters.get(1, ELEMENT, first)).isEqualTo(ActivationCount.EMPTY);
    assertThat(counters.get(1, ELEMENT, second)).isEqualTo(ActivationCount.EMPTY);
    assertThat(counters.get(1, MULTI_INSTANCE_BODY, first)).isEqualTo(ActivationCount.EMPTY);
    assertThat(counters.get(2, ELEMENT, first).count()).isEqualTo(1);
  }
}
