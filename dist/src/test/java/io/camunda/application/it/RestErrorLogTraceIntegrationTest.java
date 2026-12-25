/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.zeebe.gateway.rest.GlobalControllerExceptionHandler;
import io.camunda.zeebe.gateway.rest.ServiceErrorLoggingAdvice;
import io.camunda.zeebe.gateway.rest.mapper.RequestExecutor;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.concurrent.CompletableFuture;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Verifies that the log line of a failed REST request carries the trace of that request. It needs a
 * real server, because MockMvc does not run the asynchronous dispatch on a server thread.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = RestErrorLogTraceIntegrationTest.TestConfig.class)
class RestErrorLogTraceIntegrationTest {

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String CLIENT_SPAN_ID = "b7ad6b7169203331";

  @LocalServerPort private int port;

  private final Logger restLogger = (Logger) LogManager.getLogger("io.camunda.zeebe.gateway.rest");
  private final RecordingAppender appender = new RecordingAppender();

  @BeforeEach
  void setUp() {
    appender.start();
    restLogger.addAppender(appender);
  }

  @AfterEach
  void tearDown() {
    restLogger.removeAppender(appender);
    appender.stop();
  }

  // Each case needs its own error code, because the log lines are throttled per error code
  @ParameterizedTest
  @CsvSource({"/request-thread, 500, INTERNAL", "/background-thread, 504, DEADLINE_EXCEEDED"})
  void shouldLogFailedRequestWithItsTrace(
      final String path, final int expectedStatus, final String errorCode) throws Exception {
    // given
    final var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("traceparent", "00-%s-%s-01".formatted(TRACE_ID, CLIENT_SPAN_ID))
            .build();

    // when
    try (final var client = HttpClient.newHttpClient()) {
      final var response = client.send(request, BodyHandlers.ofString());
      assertThat(response.statusCode()).isEqualTo(expectedStatus);
    }

    // then
    await()
        .untilAsserted(
            () ->
                assertThat(appender.getAppendedEvents())
                    .singleElement()
                    .satisfies(
                        event -> {
                          assertThat(event.getMessage().getFormattedMessage())
                              .contains(path, errorCode);
                          final var context = event.getContextData();
                          assertThat(context.<String>getValue("traceId")).isEqualTo(TRACE_ID);
                          assertThat(context.<String>getValue("spanId"))
                              .as("span that the gateway created for the request")
                              .matches("[0-9a-f]{16}")
                              .isNotEqualTo(CLIENT_SPAN_ID);
                        }));
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @EnableWebSecurity
  @Import({
    FailingController.class,
    GlobalControllerExceptionHandler.class,
    ServiceErrorLoggingAdvice.class
  })
  static class TestConfig {

    @Bean
    public SecurityFilterChain permitAll(final HttpSecurity http) throws Exception {
      return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).build();
    }
  }

  @RestController
  static class FailingController {

    @GetMapping("/request-thread")
    ResponseEntity<Object> failOnRequestThread() {
      throw new ServiceException("expected", Status.INTERNAL);
    }

    @GetMapping("/background-thread")
    CompletableFuture<ResponseEntity<Object>> failOnBackgroundThread() {
      return RequestExecutor.executeServiceMethod(
          () ->
              CompletableFuture.failedFuture(
                  new ServiceException("expected", Status.DEADLINE_EXCEEDED)),
          ResponseEntity::ok);
    }
  }
}
