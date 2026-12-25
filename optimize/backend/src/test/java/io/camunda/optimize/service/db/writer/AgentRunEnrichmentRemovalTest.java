/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.writer;

import static io.camunda.optimize.service.db.writer.AgentRunEnrichmentRemoval.MAX_ATTEMPTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.optimize.service.db.writer.AgentRunEnrichmentRemoval.Attempt;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class AgentRunEnrichmentRemovalTest {

  private static final Attempt COMPLETE = new Attempt(0, List.of(), false);
  private static final Attempt CONFLICT = new Attempt(1, List.of(), false);
  private static final Attempt FAILURE = new Attempt(0, List.of("12: rejected execution"), false);
  private static final Attempt TIMED_OUT = new Attempt(0, List.of(), true);

  private final List<String> calls = new ArrayList<>();

  @Test
  void shouldNotRefreshWhenTheFirstAttemptReachesEveryRun() {
    // when
    AgentRunEnrichmentRemoval.removeWithRetries(attempts(COMPLETE), this::refresh);

    // then
    assertThat(calls).containsExactly("attempt");
  }

  @ParameterizedTest
  @MethodSource("incompleteAttempts")
  void shouldRefreshAndRepeatAnAttemptThatDidNotReachEveryRun(final Attempt incomplete) {
    // when
    AgentRunEnrichmentRemoval.removeWithRetries(attempts(incomplete, COMPLETE), this::refresh);

    // then
    assertThat(calls).containsExactly("attempt", "refresh", "attempt");
  }

  @Test
  void shouldFailWhenTheLastAttemptStillDidNotReachEveryRun() {
    // given
    final Supplier<Attempt> attempts = attempts(CONFLICT, FAILURE, TIMED_OUT, COMPLETE);

    // when / then
    assertThatThrownBy(() -> AgentRunEnrichmentRemoval.removeWithRetries(attempts, this::refresh))
        .isInstanceOf(OptimizeRuntimeException.class)
        .hasMessageContaining("in " + MAX_ATTEMPTS + " attempts")
        .hasMessageContaining("timed out: true");
    assertThat(calls)
        .containsExactly("attempt", "refresh", "attempt", "refresh", "attempt")
        .filteredOn("attempt"::equals)
        .hasSize(MAX_ATTEMPTS);
  }

  @Test
  void shouldReachEveryRunOnlyWithoutConflictsFailuresAndTimeout() {
    // when / then
    assertThat(COMPLETE.reachedEveryRun()).isTrue();
    assertThat(incompleteAttempts()).noneMatch(Attempt::reachedEveryRun);
  }

  private static List<Attempt> incompleteAttempts() {
    return List.of(CONFLICT, FAILURE, TIMED_OUT);
  }

  private Supplier<Attempt> attempts(final Attempt... results) {
    final Deque<Attempt> remaining = new ArrayDeque<>(List.of(results));
    return () -> {
      calls.add("attempt");
      return remaining.removeFirst();
    };
  }

  private void refresh() {
    calls.add("refresh");
  }
}
