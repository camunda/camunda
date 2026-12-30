/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.ProblemDetail;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.client.impl.http.HttpCamundaFuture;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.config.StarterProperties;
import io.camunda.zeebe.config.StarterProperties.WorkloadModel;
import io.camunda.zeebe.metrics.StarterMetricsDoc;
import io.camunda.zeebe.util.LogRecorder;
import io.camunda.zeebe.util.PayloadReader;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ConnectException;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class ProcessInstanceCreatorTest {

  @TestFactory
  Stream<DynamicTest> shouldWarnOnceAboutRepeatedlyFailingStarts() {
    return DynamicTest.stream(
        failures(),
        Throwable::toString,
        failure -> {
          final var registry = new SimpleMeterRegistry();
          try (final var logs = LogRecorder.of(ProcessInstanceCreator.class);
              final var creator = newCreatorWithFailingStarts(failure, registry)) {
            // when
            creator.start();
            await().until(() -> failedStarts(registry) >= 3);

            // then
            assertThat(logs.events())
                .singleElement()
                .satisfies(
                    event -> {
                      assertThat(event.getLevel()).isEqualTo(Level.WARN);
                      assertThat(event.getThrown()).hasCause(failure);
                    });
          }
        });
  }

  @TestFactory
  Stream<DynamicTest> shouldNotWarnAboutStartsRejectedByBackpressure() {
    return DynamicTest.stream(
        backpressure(),
        Throwable::toString,
        rejection -> {
          final var registry = new SimpleMeterRegistry();
          try (final var logs = LogRecorder.of(ProcessInstanceCreator.class);
              final var creator = newCreatorWithFailingStarts(rejection, registry)) {
            // when
            creator.start();
            await().until(() -> failedStarts(registry) >= 3);

            // then
            assertThat(logs.events()).isEmpty();
          }
        });
  }

  @Test
  void shouldLogBusinessKeyOfFailedRequest() {
    // given — the second request fails once a later one has been sent
    final var pending = new HttpCamundaFuture<ProcessInstanceEvent>();
    final var failing = new HttpCamundaFuture<ProcessInstanceEvent>();
    final var registry = new SimpleMeterRegistry();
    try (final var logs = LogRecorder.of(ProcessInstanceCreator.class);
        final var creator = newCreator(starterProperties(), registry, pending, failing, pending)) {
      creator.start();
      await().until(() -> submissions(registry, "submitted") >= 3);

      // when
      failing.completeExceptionally(new ConnectException("Connection refused"));

      // then
      assertThat(logs.events())
          .singleElement()
          .satisfies(
              event ->
                  assertThat(event.getMessage().getFormattedMessage()).endsWith("business key 2"));
    }
  }

  @Test
  void shouldWarnAboutStartFailingAfterStartsWereSkipped() {
    // given — no response yet, so requests pile up to the limit and further starts are skipped,
    // which is logged at debug level
    final var response = new HttpCamundaFuture<ProcessInstanceEvent>();
    final var starterProperties = starterProperties();
    starterProperties.setRate(100);
    starterProperties.setWorkloadModel(WorkloadModel.CLOSED);
    final var registry = new SimpleMeterRegistry();
    try (final var logs = LogRecorder.withDebugEnabled(ProcessInstanceCreator.class);
        final var creator = newCreator(starterProperties, registry, response)) {
      creator.start();
      // A skip is counted before it is logged, so only the second one shows that a line was logged.
      await().until(() -> submissions(registry, "skipped") >= 2);

      // when
      response.completeExceptionally(new ConnectException("Connection refused"));

      // then
      assertThat(logs.events())
          .singleElement()
          .extracting(LogEvent::getLevel)
          .isEqualTo(Level.WARN);
    }
  }

  static Stream<Throwable> failures() {
    return Stream.of(
        new StatusRuntimeException(Status.NOT_FOUND),
        problem(404, "NOT_FOUND"),
        problem(503, "UNAVAILABLE"),
        new ClientHttpException(401, "Unauthorized"),
        new ConnectException("Connection refused"));
  }

  static Stream<Throwable> backpressure() {
    return Stream.of(
        new StatusRuntimeException(Status.RESOURCE_EXHAUSTED),
        new ClientHttpException(429, "Too Many Requests"),
        problem(503, "RESOURCE_EXHAUSTED"));
  }

  private static ProblemException problem(final int status, final String title) {
    return new ProblemException(status, title, new ProblemDetail().setTitle(title));
  }

  private static ProcessInstanceCreator newCreatorWithFailingStarts(
      final Throwable failure, final SimpleMeterRegistry registry) {
    final var response = new HttpCamundaFuture<ProcessInstanceEvent>();
    response.completeExceptionally(failure);
    return newCreator(starterProperties(), registry, response);
  }

  private static StarterProperties starterProperties() {
    final var starterProperties = new StarterProperties();
    // One thread, so that a counted failure means that the previous one is fully handled.
    starterProperties.setThreads(1);
    return starterProperties;
  }

  /** The start requests get the responses in order, and the last one from then on. */
  @SafeVarargs
  @SuppressWarnings("unchecked")
  private static ProcessInstanceCreator newCreator(
      final StarterProperties starterProperties,
      final SimpleMeterRegistry registry,
      final HttpCamundaFuture<ProcessInstanceEvent> response,
      final HttpCamundaFuture<ProcessInstanceEvent>... nextResponses) {
    final var client = mock(CamundaClient.class, RETURNS_DEEP_STUBS);
    when(client
            .newCreateInstanceCommand()
            .bpmnProcessId(anyString())
            .latestVersion()
            .variables(any(Map.class))
            .send())
        .thenReturn(response, nextResponses);
    final var payloadReader = mock(PayloadReader.class);
    when(payloadReader.readPayload(any())).thenReturn("{}");
    final var properties = new LoadTesterProperties();
    properties.setStarter(starterProperties);
    return new ProcessInstanceCreator(
        client, properties, registry, payloadReader, mock(StarterLivenessIndicator.class));
  }

  private static double submissions(final SimpleMeterRegistry registry, final String outcome) {
    return registry
        .get(StarterMetricsDoc.PROCESS_INSTANCES_SUBMISSIONS.getName())
        .tag("outcome", outcome)
        .counter()
        .count();
  }

  private static double failedStarts(final SimpleMeterRegistry registry) {
    return registry
        .find(StarterMetricsDoc.PROCESS_INSTANCES_STARTED.getName())
        .tag("outcome", "failure")
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }
}
