/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class WarnRateLimitTest {

  @Test
  void shouldAllowTheFirstWarningForASubjectAndSuppressTheNextWithinTheInterval() {
    // given
    final var subject = "http://idp.example.com/" + UUID.randomUUID();

    // when
    final var first = WarnRateLimit.shouldWarn(subject);
    final var second = WarnRateLimit.shouldWarn(subject);

    // then
    assertThat(first).isTrue();
    assertThat(second).isFalse();
  }

  @Test
  void shouldTrackEachSubjectSeparately() {
    // given
    final var one = "http://one.example.com/" + UUID.randomUUID();
    final var two = "http://two.example.com/" + UUID.randomUUID();

    // when
    final var firstForOne = WarnRateLimit.shouldWarn(one);
    final var firstForTwo = WarnRateLimit.shouldWarn(two);

    // then
    assertThat(firstForOne).isTrue();
    assertThat(firstForTwo).isTrue();
  }

  @Test
  void shouldBoundTheNumberOfSubjectsItRemembers() {
    // when
    for (var i = 0; i < WarnRateLimit.MAX_TRACKED_SUBJECTS * 2; i++) {
      WarnRateLimit.shouldWarn("http://idp.example.com/" + UUID.randomUUID());
    }

    // then
    assertThat(WarnRateLimit.trackedSubjectCount())
        .isLessThanOrEqualTo(WarnRateLimit.MAX_TRACKED_SUBJECTS);
  }

  @Test
  void shouldDropSubjectsWhoseLastWarningIsOlderThanTheInterval() {
    // given
    final var subject = "http://idp.example.com/" + UUID.randomUUID();
    WarnRateLimit.shouldWarn(subject);

    // when everything recorded so far is older than a minute
    WarnRateLimit.removeIdleSubjects(System.nanoTime() + Duration.ofMinutes(2).toNanos());

    // then
    assertThat(WarnRateLimit.trackedSubjectCount()).isZero();
    assertThat(WarnRateLimit.shouldWarn(subject)).isTrue();
  }
}
