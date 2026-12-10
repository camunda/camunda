/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

final class StickyFlushFailureTest {

  private final StickyFlushFailure flushFailure = new StickyFlushFailure();

  @Test
  void shouldKeepFirstFailure() {
    // given
    final var first = new IOException("first");
    flushFailure.record(first);

    // when
    flushFailure.record(new IOException("second"));

    // then
    assertThat(flushFailure.get()).isSameAs(first);
  }

  @Test
  void shouldNotifyListenerOfFirstFailureOnly() {
    // given
    final var notified = new ArrayList<Throwable>();
    flushFailure.setListener(notified::add);
    final var first = new IOException("first");

    // when
    flushFailure.record(first);
    flushFailure.record(new IOException("second"));

    // then
    assertThat(notified).containsExactly(first);
  }

  @Test
  void shouldNotifyLateListenerOfEarlierFailure() {
    // given - e.g. a failure in the background before the listener is set
    final var failure = new IOException("failure");
    flushFailure.record(failure);
    final var notified = new ArrayList<Throwable>();

    // when
    flushFailure.setListener(notified::add);

    // then
    assertThat(notified).containsExactly(failure);
  }
}
