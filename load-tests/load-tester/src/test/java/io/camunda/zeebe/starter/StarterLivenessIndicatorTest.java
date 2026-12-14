/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.api.ProblemDetail;
import io.camunda.client.api.command.ProblemException;
import io.camunda.zeebe.config.StarterProperties;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

class StarterLivenessIndicatorTest {

  private final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
  private final InstantSource clock = now::get;

  private StarterLivenessIndicator indicator() {
    final var properties = new StarterProperties();
    return new StarterLivenessIndicator(properties, clock);
  }

  private void advance(final long seconds) {
    now.set(now.get().plusSeconds(seconds));
  }

  @Test
  void shouldBeDownImmediatelyAfterAFatalError() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();
    indicator.recordResult(null);

    // when
    indicator.recordFatal(new OutOfMemoryError("boom"));

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void shouldBeUpBeforeTheStarterIsConnected() {
    // given
    final var indicator = indicator();

    // when
    advance(3600);

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldBeUpWhileRequestsSucceed() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();

    // when
    advance(100);
    indicator.recordResult(null);
    advance(100);

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldBeDownWhenNothingSucceededWithinTheAgeAfterStart() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();

    // when
    advance(121);

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void shouldBeDownWhenOnlyFailuresArrive() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();

    // when
    for (int i = 0; i < 121; i++) {
      advance(1);
      indicator.recordResult(
          new CompletionException(new StatusRuntimeException(io.grpc.Status.UNAUTHENTICATED)));
    }

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void shouldTreatBackpressureAsAlive() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();

    // when
    for (int i = 0; i < 240; i++) {
      advance(1);
      indicator.recordResult(new StatusRuntimeException(io.grpc.Status.RESOURCE_EXHAUSTED));
    }

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldTreatSuspendedDefinitionRejectionsAsAlive() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();
    final var rejection =
        new CompletionException(
            new ProblemException(
                409,
                "Failed with code 409: 'Conflict",
                new ProblemDetail()
                    .setStatus(409)
                    .setDetail(
                        "Expected to create instance of process with ID 'bankDisputeHandling' and"
                            + " version 1 (key 2251799813685249), but it is suspended")));

    // when
    for (int i = 0; i < 240; i++) {
      advance(1);
      indicator.recordResult(rejection);
    }

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldBeUpAfterRunFinished() {
    // given
    final var indicator = indicator();
    indicator.recordStarted();
    indicator.recordFinished();

    // when
    advance(3600);

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  private StarterLivenessIndicator lowRateIndicator() {
    final var properties = new StarterProperties();
    properties.setRate(2);
    properties.setRateDuration(Duration.ofMinutes(10));
    return new StarterLivenessIndicator(properties, clock);
  }

  @Test
  void shouldBeUpUntilTwiceTheRequestIntervalAtLowRate() {
    // given
    final var indicator = lowRateIndicator();
    indicator.recordStarted();

    // when
    advance(600);

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldBeDownAfterTwiceTheRequestIntervalAtLowRate() {
    // given
    final var indicator = lowRateIndicator();
    indicator.recordStarted();

    // when
    advance(601);

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }
}
