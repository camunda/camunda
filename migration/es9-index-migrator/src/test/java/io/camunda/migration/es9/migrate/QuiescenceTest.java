/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.migration.es9.es.ClusterInspector;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

final class QuiescenceTest {

  private final ClusterInspector inspector = mock(ClusterInspector.class);
  private final Quiescence quiescence =
      new Quiescence(inspector, Duration.ofMillis(200), Duration.ofMillis(5), Clock.systemUTC());

  @Test
  void shouldReturnAtOnceWhenNothingRuns() throws IOException {
    // given
    when(inspector.runningSnapshots()).thenReturn(List.of());
    when(inspector.foreignWriteTasks()).thenReturn(List.of());

    // when
    final var busy = quiescence.await();

    // then
    assertThat(busy).isEmpty();
    verify(inspector, times(1)).runningSnapshots();
    verify(inspector, times(1)).foreignWriteTasks();
  }

  @Test
  void shouldWaitForARunningSnapshotToEnd() throws IOException {
    // given
    when(inspector.runningSnapshots()).thenReturn(List.of("repo/snap-1")).thenReturn(List.of());
    when(inspector.foreignWriteTasks()).thenReturn(List.of());

    // when
    final var busy = quiescence.await();

    // then: it polled until the snapshot ended, looked at the tasks only once it had, and stopped
    assertThat(busy).isEmpty();
    verify(inspector, times(2)).runningSnapshots();
    verify(inspector, times(1)).foreignWriteTasks();
  }

  @Test
  void shouldWaitForAForeignTaskToEnd() throws IOException {
    // given
    when(inspector.runningSnapshots()).thenReturn(List.of());
    when(inspector.foreignWriteTasks())
        .thenReturn(List.of("indices:data/write/update/byquery n1:7"))
        .thenReturn(List.of());

    // when
    final var busy = quiescence.await();

    // then
    assertThat(busy).isEmpty();
    verify(inspector, times(2)).runningSnapshots();
    verify(inspector, times(2)).foreignWriteTasks();
  }

  @Test
  void shouldReportTheSnapshotThatOutlivesTheTimeout() throws IOException {
    // given
    when(inspector.runningSnapshots()).thenReturn(List.of("repo/snap-1"));

    // when
    final var busy = quiescence.await();

    // then
    assertThat(busy)
        .hasValueSatisfying(reason -> assertThat(reason).contains("repo/snap-1", "PT0.2S"));
    verifyPolledAtTheInterval();
  }

  @Test
  void shouldReportTheTaskThatOutlivesTheTimeout() throws IOException {
    // given
    when(inspector.runningSnapshots()).thenReturn(List.of());
    when(inspector.foreignWriteTasks()).thenReturn(List.of("indices:data/write/reindex n1:7"));

    // when
    final var busy = quiescence.await();

    // then
    assertThat(busy).hasValueSatisfying(reason -> assertThat(reason).contains("n1:7"));
    verifyPolledAtTheInterval();
  }

  /** It polled more than once, and every poll is followed by a sleep of the interval. */
  private void verifyPolledAtTheInterval() throws IOException {
    // 200 ms timeout / 5 ms interval: at most 40 sleeps, so at most 41 polls
    verify(inspector, atLeast(2)).runningSnapshots();
    verify(inspector, atMost(41)).runningSnapshots();
  }
}
