/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class DeleteRetryTest {
  @Test
  void shouldBackOffAndRejectKeysOutsideTheLastRequest() {
    // given
    final var delays = new ArrayList<Long>();
    final var retry = new DeleteRetry(delays::add);
    final var requests = new ArrayList<List<String>>();
    final var errors = List.of(List.of("b", "c"), List.of("c"), List.of("b")).iterator();

    // when
    final var failures =
        retry.run(
            List.of("a", "b", "c"),
            keys -> {
              requests.add(keys);
              return errors.next();
            },
            key -> true,
            key -> key);

    // then
    assertThat(requests).containsExactly(List.of("a", "b", "c"), List.of("b", "c"), List.of("c"));
    assertThat(failures).containsExactly("b");
    assertThat(delays)
        .satisfiesExactly(
            first -> assertThat(first).isBetween(100L, 199L),
            second -> assertThat(second).isBetween(200L, 399L));
  }

  @Test
  void shouldFailWithoutBackoffWhenAnyKeyHasAPermanentError() {
    // given
    final var delays = new ArrayList<Long>();
    final var keys = List.of("busy", "denied");

    // when
    final var failures =
        new DeleteRetry(delays::add).run(keys, batch -> batch, "busy"::equals, key -> key);

    // then
    assertThat(delays).isEmpty();
    assertThat(failures).isEqualTo(keys);
  }

  @Test
  void shouldRestoreInterruptAndAbortDuringBackoff() {
    // given
    final var retry =
        new DeleteRetry(
            ignored -> {
              throw new InterruptedException();
            });

    // when / then
    try {
      assertThatThrownBy(() -> retry.run(List.of("a"), batch -> batch, key -> true, key -> key))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
