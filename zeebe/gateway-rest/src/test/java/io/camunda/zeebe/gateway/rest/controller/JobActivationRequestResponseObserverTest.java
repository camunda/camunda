/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.gateway.mapping.http.GatewayErrorMapper;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

@ExtendWith(OutputCaptureExtension.class)
final class JobActivationRequestResponseObserverTest {

  private final CompletableFuture<ResponseEntity<Object>> result = new CompletableFuture<>();
  private final JobActivationRequestResponseObserver observer =
      new JobActivationRequestResponseObserver(result);

  @Test
  void shouldAnswerCanceledRequestWithoutLoggingAnError(final CapturedOutput output) {
    // given
    final var canceled =
        GatewayErrorMapper.REQUEST_CANCELED_EXCEPTION_PROVIDER.apply("Request canceled");

    // when
    observer.onError(canceled);

    // then
    assertThat(output).doesNotContain("ERROR");
    final var response = result.join();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getBody()).isInstanceOf(ProblemDetail.class);
    assertThat(((ProblemDetail) response.getBody()).getTitle()).isEqualTo("CANCELLED");
  }
}
