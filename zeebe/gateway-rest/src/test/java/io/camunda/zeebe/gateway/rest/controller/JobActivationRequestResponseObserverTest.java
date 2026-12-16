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
import io.camunda.service.exception.ErrorMapper;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import java.util.concurrent.CompletableFuture;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

final class JobActivationRequestResponseObserverTest {

  private final CompletableFuture<ResponseEntity<Object>> result = new CompletableFuture<>();
  private final JobActivationRequestResponseObserver observer =
      new JobActivationRequestResponseObserver(result);
  private final RecordingAppender recorder = new RecordingAppender();
  private final Logger errorMapperLogger = (Logger) LogManager.getLogger(ErrorMapper.class);
  private final Logger gatewayErrorMapperLogger =
      (Logger) LogManager.getLogger(GatewayErrorMapper.class);

  @BeforeEach
  void setUp() {
    recorder.start();
    errorMapperLogger.addAppender(recorder);
    gatewayErrorMapperLogger.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    errorMapperLogger.removeAppender(recorder);
    gatewayErrorMapperLogger.removeAppender(recorder);
    recorder.stop();
  }

  @Test
  void shouldAnswerCanceledRequestWithoutLoggingAnError() {
    // given
    final Throwable canceled =
        GatewayErrorMapper.REQUEST_CANCELED_EXCEPTION_PROVIDER.apply("Request canceled");

    // when
    observer.onError(canceled);

    // then
    assertThat(recorder.getAppendedEvents())
        .extracting(LogEvent::getLevel)
        .doesNotContain(Level.ERROR);
    final var response = result.join();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getBody()).isInstanceOf(ProblemDetail.class);
    assertThat(((ProblemDetail) response.getBody()).getTitle()).isEqualTo("CANCELLED");
  }
}
