/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

final class SegmentedJournalBuilderTest {

  private final SegmentedJournalBuilder builder =
      new SegmentedJournalBuilder(new SimpleMeterRegistry());

  @Test
  void shouldAcceptPositiveSlowFlushThreshold() {
    // when
    final var result = builder.withSlowFlushThreshold(Duration.ofNanos(1));

    // then
    assertThat(result).isSameAs(builder);
  }

  @Test
  void shouldRejectZeroSlowFlushThreshold() {
    // when + then
    assertThatThrownBy(() -> builder.withSlowFlushThreshold(Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("slowFlushThreshold must be positive");
  }

  @Test
  void shouldRejectNegativeSlowFlushThreshold() {
    // when + then
    assertThatThrownBy(() -> builder.withSlowFlushThreshold(Duration.ofMillis(-1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("slowFlushThreshold must be positive");
  }

  @Test
  void shouldRejectMissingSlowFlushThreshold() {
    // when + then
    assertThatThrownBy(() -> builder.withSlowFlushThreshold(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("slowFlushThreshold cannot be null");
  }
}
