/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;

final class JobActivationsEndpointTest {

  @Test
  void shouldReturnHttpInternalServerErrorOnTimeout() {
    // given
    final var endpoint = new JobActivationsEndpoint(CompletableFuture::new, Duration.ofMillis(1));

    // when
    final var response = endpoint.cancelAll();

    // then
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getBody())
        .isEqualTo(
            Map.of(
                "error",
                "Failed to cancel the pending job activation requests: timed out after PT0.001S;"
                    + " the requests may still be cancelled afterwards"));
  }

  @Test
  void shouldReturnHttpInternalServerErrorAndKeepInterruptFlagWhenInterrupted() {
    // given
    final var endpoint = new JobActivationsEndpoint(CompletableFuture::new);
    Thread.currentThread().interrupt();

    // when
    final WebEndpointResponse<?> response;
    try {
      response = endpoint.cancelAll();
    } finally {
      // then - clear the flag, so it doesn't leak into other tests
      assertThat(Thread.interrupted()).isTrue();
    }
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getBody())
        .isEqualTo(
            Map.of(
                "error",
                "Failed to cancel the pending job activation requests: interrupted while waiting"
                    + " for the cancellation"));
  }
}
