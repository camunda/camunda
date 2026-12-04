/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.annotation.Bean;

/** Sends real requests to the endpoint, enabled the same way as users opt in to it. */
@SpringBootTest(
    classes = JobActivationsEndpointWebTest.TestConfig.class,
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      "management.server.port=0",
      "management.endpoints.web.exposure.include=jobActivations",
      "management.endpoint.jobActivations.access=unrestricted"
    })
final class JobActivationsEndpointWebTest {

  @LocalManagementPort private int managementPort;
  @Autowired private JobActivationsEndpoint.Service service;

  @BeforeEach
  void setUp() {
    reset(service);
  }

  @Test
  void shouldReturnNumberOfCancelledRequests() throws Exception {
    // given
    when(service.cancelAll()).thenReturn(CompletableFuture.completedFuture(3));

    // when
    final var response = sendDelete();

    // then
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("{\"cancelledRequests\":3}");
  }

  @Test
  void shouldReturnHttpInternalServerErrorOnFailure() throws Exception {
    // given
    when(service.cancelAll())
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("actor closed")));

    // when
    final var response = sendDelete();

    // then
    assertThat(response.statusCode()).isEqualTo(500);
    assertThat(response.body())
        .isEqualTo(
            "{\"message\":\"Failed to cancel the pending job activation requests: actor closed\"}");
  }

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
                "message",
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
                "message",
                "Failed to cancel the pending job activation requests: interrupted while waiting"
                    + " for the cancellation"));
  }

  private HttpResponse<String> sendDelete() throws Exception {
    return sendDelete(managementPort);
  }

  static HttpResponse<String> sendDelete(final int managementPort) throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      final var request =
          HttpRequest.newBuilder()
              .uri(URI.create("http://localhost:" + managementPort + "/actuator/jobActivations"))
              .DELETE()
              .build();
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class TestConfig {
    @Bean
    JobActivationsEndpoint.Service jobActivationsService() {
      return mock(JobActivationsEndpoint.Service.class);
    }

    @Bean
    JobActivationsEndpoint jobActivationsEndpoint(final JobActivationsEndpoint.Service service) {
      return new JobActivationsEndpoint(service);
    }
  }
}
