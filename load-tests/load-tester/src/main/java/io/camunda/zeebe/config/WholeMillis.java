/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Cuts the durations that the code reading them uses in whole milliseconds, so that they are
 * printed as used: a delay of half a millisecond is {@code 0ms}, which is no delay.
 */
@NullMarked
final class WholeMillis {

  private WholeMillis() {}

  /**
   * Replaces the durations among the values that are cut by the code reading them with the duration
   * it uses.
   *
   * @param values the printed values by setting, of which the durations are replaced in place
   * @param isCut whether the code reading the setting cuts its duration to whole milliseconds
   */
  static void cutDurations(
      final Map<String, @Nullable Object> values, final Predicate<String> isCut) {
    for (final var entry : values.entrySet()) {
      if (isCut.test(entry.getKey()) && entry.getValue() instanceof final Duration duration) {
        entry.setValue(of(duration));
      }
    }
  }

  /**
   * The duration cut to whole milliseconds. A duration too long for that is left as it is, as the
   * code that reads it rejects it.
   */
  private static Duration of(final Duration duration) {
    try {
      return Duration.ofMillis(duration.toMillis());
    } catch (final ArithmeticException tooLong) {
      return duration;
    }
  }
}
