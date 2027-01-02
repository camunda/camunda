/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.api.ProblemDetail;
import io.camunda.client.api.command.ProblemException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

class ErrorTypeTest {

  @Test
  void shouldDetectWrappedBackpressure() {
    // given
    final var exhausted =
        new CompletionException(new StatusRuntimeException(Status.RESOURCE_EXHAUSTED));

    // when / then
    assertThat(ErrorType.isBackpressure(exhausted)).isTrue();
  }

  @Test
  void shouldDetectBackpressureSentOverRest() {
    // given — the REST gateway answers a broker's RESOURCE_EXHAUSTED with a 503
    final var exhausted = new CompletionException(problem(503, "RESOURCE_EXHAUSTED"));

    // when / then
    assertThat(ErrorType.isBackpressure(exhausted)).isTrue();
    assertThat(ErrorType.of(exhausted)).isEqualTo("http_503");
  }

  @Test
  void shouldNotTreatUnavailableClusterAsBackpressureOverRest() {
    // given
    final var unavailable = problem(503, "UNAVAILABLE");

    // when / then
    assertThat(ErrorType.isBackpressure(unavailable)).isFalse();
  }

  @Test
  void shouldNotTreatOtherFailuresAsBackpressure() {
    // given
    final var unauthenticated = new StatusRuntimeException(Status.UNAUTHENTICATED);
    final var unavailable = new StatusRuntimeException(Status.UNAVAILABLE);

    // when / then
    assertThat(ErrorType.isBackpressure(unauthenticated)).isFalse();
    assertThat(ErrorType.isBackpressure(unavailable)).isFalse();
    assertThat(ErrorType.isBackpressure(new RuntimeException("boom"))).isFalse();
  }

  private static ProblemException problem(final int status, final String title) {
    return new ProblemException(status, title, new ProblemDetail().setTitle(title));
  }
}
