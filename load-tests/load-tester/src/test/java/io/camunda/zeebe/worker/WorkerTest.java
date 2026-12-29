/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.worker;

import static io.camunda.zeebe.metrics.WorkerMetricsDoc.JOB_COMPLETIONS;
import static io.camunda.zeebe.metrics.WorkerMetricsDoc.MESSAGE_PUBLICATIONS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.annotation.customizer.JobWorkerValueCustomizer;
import io.camunda.client.api.CamundaFuture;
import io.camunda.client.api.ProblemDetail;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.command.CompleteJobCommandStep1;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.command.PublishMessageCommandStep1;
import io.camunda.client.api.command.PublishMessageCommandStep1.PublishMessageCommandStep2;
import io.camunda.client.api.command.PublishMessageCommandStep1.PublishMessageCommandStep3;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.response.CompleteJobResponse;
import io.camunda.client.api.response.PublishMessageResponse;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.impl.http.HttpCamundaFuture;
import io.camunda.client.spring.properties.CamundaClientJobWorkerProperties;
import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.PropertyBasedJobWorkerValueCustomizer;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.config.WorkerProperties;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import io.camunda.zeebe.metrics.WorkerMetricsDoc;
import io.camunda.zeebe.util.LogRecorder;
import io.camunda.zeebe.util.PayloadReader;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class WorkerTest {

  private static final String JOB_TYPE = "test-task";

  private static final String CORRELATION_KEY_VAR = "correlationKey-var";
  private static final String CORRELATION_KEY_VALUE = "abc";
  private static final String MESSAGE_NAME = "messageName";
  private static final Duration COMPLETION_DELAY = Duration.ofMillis(250);

  private final MeterRegistry registry = new SimpleMeterRegistry();

  @Test
  void shouldResolveDefaultJobType() {
    // given
    final var customizers = List.of(customizer(Map.of(), "default-task"));

    // when
    final var jobType = Worker.resolveJobType(customizers);

    // then
    assertThat(jobType).isEqualTo("default-task");
  }

  @Test
  void shouldResolveJobTypeFromWorkerOverride() {
    // given — an override keyed by the default type changes the type the worker subscribes to
    final var override = new CamundaClientJobWorkerProperties();
    override.setType("other-task");
    final var customizers = List.of(customizer(Map.of("default-task", override), "default-task"));

    // when
    final var jobType = Worker.resolveJobType(customizers);

    // then
    assertThat(jobType).isEqualTo("other-task");
  }

  @Test
  void shouldApplyCompletionDelayWhenPublishMessageFails() throws Exception {
    // given — worker configured to send a message before completing, with a publish that fails
    final var jobClient = mock(JobClient.class);
    final var job = mockJob();
    final var client = mock(CamundaClient.class);
    mockFailingPublish(client);
    final var worker = newWorker(client, sendMessageProperties());

    // when
    final long elapsed = timeHandleJob(worker, jobClient, job);

    // then — the configured completion delay still elapses on the failure path
    assertThat(elapsed)
        .describedAs("handleJob should honour the completion delay even when message publish fails")
        .isGreaterThanOrEqualTo(COMPLETION_DELAY.toMillis());
    // and — the job is neither completed nor explicitly failed; it is left to time out
    verify(jobClient, never()).newCompleteCommand(anyLong());
    verify(jobClient, never()).newCompleteCommand(job);
    verify(jobClient, never()).newFailCommand(anyLong());
    verify(jobClient, never()).newFailCommand(job);
  }

  @Test
  void shouldApplyCompletionDelayOnSuccessfulPublishAndComplete() throws Exception {
    // given — worker configured to send a message before completing, with a publish that succeeds
    final var jobClient = mock(JobClient.class);
    final var job = mockJob();
    final var client = mock(CamundaClient.class);
    mockSuccessfulPublish(client);
    final var completeStep = mockCompleteJob(jobClient);
    final var worker = newWorker(client, sendMessageProperties());

    // when
    final long elapsed = timeHandleJob(worker, jobClient, job);

    // then — the delay is honoured and a complete command is dispatched
    assertThat(elapsed)
        .describedAs("handleJob should honour the completion delay on the success path")
        .isGreaterThanOrEqualTo(COMPLETION_DELAY.toMillis());
    verify(jobClient).newCompleteCommand(job.getKey());
    verify(completeStep).send();
    assertThat(registry.get(WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getName()).gauge().value())
        .isZero();
    assertThat(count(JOB_COMPLETIONS, "outcome", "success")).isEqualTo(1);
  }

  @Test
  void shouldCountFailedMessagePublication() throws Exception {
    // given — a publish that fails with an HTTP 503
    final var client = mock(CamundaClient.class);
    mockFailingPublish(client, new ClientHttpException(503, "Service Unavailable"));
    final var worker = newWorker(client, sendMessageProperties());

    // when
    worker.handleJob(mock(JobClient.class), mockJob());

    // then
    assertThat(count(MESSAGE_PUBLICATIONS, "outcome", "failure", "error", "http_503")).isEqualTo(1);
    assertThat(count(MESSAGE_PUBLICATIONS, "outcome", "success")).isZero();
  }

  @Test
  void shouldCountSuccessfulMessagePublication() throws Exception {
    // given
    final var jobClient = mock(JobClient.class);
    final var client = mock(CamundaClient.class);
    mockSuccessfulPublish(client);
    mockCompleteJob(jobClient);
    final var worker = newWorker(client, sendMessageProperties());

    // when
    worker.handleJob(jobClient, mockJob());

    // then
    assertThat(count(MESSAGE_PUBLICATIONS, "outcome", "success")).isEqualTo(1);
  }

  @Test
  void shouldRecordJobResultsWithoutWaitingForEarlierCompletions() {
    // given
    final var worker = newWorkerWithoutDelay();
    final var jobClient = mock(JobClient.class);
    final var first = new HttpCamundaFuture<CompleteJobResponse>();
    final var second = new HttpCamundaFuture<CompleteJobResponse>();
    when(mockCompleteJob(jobClient).send()).thenReturn(first).thenReturn(second);
    final var pending = registry.get(WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getName()).gauge();

    // when
    worker.handleJob(jobClient, mockJob());
    worker.handleJob(jobClient, mockJob());

    // then
    assertThat(pending.value()).isEqualTo(2);

    // when
    second.complete(null);

    // then
    assertThat(pending.value()).isEqualTo(1);
    assertThat(count(JOB_COMPLETIONS, "outcome", "success")).isEqualTo(1);

    // when
    first.complete(null);

    // then
    assertThat(pending.value()).isZero();
    assertThat(count(JOB_COMPLETIONS, "outcome", "success")).isEqualTo(2);
  }

  @Test
  void shouldCountFailedJobCompletionByHttpStatus() {
    // given
    final var worker = newWorkerWithoutDelay();
    final var jobClient = mock(JobClient.class);
    final var completion = new HttpCamundaFuture<CompleteJobResponse>();
    completion.completeExceptionally(new ClientHttpException(503, "Service Unavailable"));
    when(mockCompleteJob(jobClient).send()).thenReturn(completion);

    // when
    worker.handleJob(jobClient, mockJob());

    // then
    assertThat(count(JOB_COMPLETIONS, "outcome", "failure", "error", "http_503")).isEqualTo(1);
    assertThat(count(JOB_COMPLETIONS, "outcome", "success")).isZero();
    assertThat(registry.get(WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getName()).gauge().value())
        .isZero();
  }

  @TestFactory
  Stream<DynamicTest> shouldWarnOnceAboutRepeatedlyFailingJobCompletions() {
    return DynamicTest.stream(
        failures(),
        Throwable::toString,
        failure -> {
          try (final var logs = LogRecorder.of(Worker.class)) {
            // given
            final var worker = newWorkerWithoutDelay();
            final var jobClient = mockFailingCompleteJob(failure);

            // when
            worker.handleJob(jobClient, mockJob());
            worker.handleJob(jobClient, mockJob());

            // then
            assertThat(logs.events())
                .singleElement()
                .satisfies(
                    event -> {
                      assertThat(event.getLevel()).isEqualTo(Level.WARN);
                      assertThat(event.getThrown()).isSameAs(failure);
                    });
          }
        });
  }

  @TestFactory
  Stream<DynamicTest> shouldNotWarnAboutJobCompletionsRejectedByBackpressure() {
    return DynamicTest.stream(
        backpressure(),
        Throwable::toString,
        rejection -> {
          try (final var logs = LogRecorder.of(Worker.class)) {
            // given
            final var worker = newWorkerWithoutDelay();
            final var jobClient = mockFailingCompleteJob(rejection);

            // when
            worker.handleJob(jobClient, mockJob());

            // then
            assertThat(logs.events()).isEmpty();
          }
        });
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

  @Test
  void shouldExposeClientInfoWithStaticConfiguration() {
    // given
    final var client = mock(CamundaClient.class);

    // when
    newWorker(client, sendMessageProperties());

    // then
    final var gauge =
        registry
            .get(WorkerMetricsDoc.CLIENT_INFO.getName())
            .tag("name", "worker")
            .tag("job_type", JOB_TYPE)
            .tag("completion_delay", COMPLETION_DELAY.toString())
            .tag("send_message", "true")
            .gauge();
    assertThat(gauge.value()).isEqualTo(1.0);
  }

  private static long timeHandleJob(
      final Worker worker, final JobClient jobClient, final ActivatedJob job) {
    final long start = System.currentTimeMillis();
    worker.handleJob(jobClient, job);
    return System.currentTimeMillis() - start;
  }

  private static ActivatedJob mockJob() {
    final var job = mock(ActivatedJob.class);
    when(job.getKey()).thenReturn(42L);
    when(job.getVariable(CORRELATION_KEY_VAR)).thenReturn(CORRELATION_KEY_VALUE);
    return job;
  }

  private static WorkerProperties sendMessageProperties() {
    final var props = new WorkerProperties();
    props.setSendMessage(true);
    props.setMessageName(MESSAGE_NAME);
    props.setCorrelationKeyVariableName(CORRELATION_KEY_VAR);
    props.setCompletionDelay(COMPLETION_DELAY);
    return props;
  }

  private Worker newWorkerWithoutDelay() {
    final var properties = new WorkerProperties();
    properties.setCompletionDelay(Duration.ZERO);
    return newWorker(mock(CamundaClient.class), properties);
  }

  private Worker newWorker(final CamundaClient client, final WorkerProperties workerProps) {
    final var properties = new LoadTesterProperties();
    properties.setWorker(workerProps);
    final var payloadReader = mock(PayloadReader.class);
    when(payloadReader.readPayload(anyString())).thenReturn("{}");
    final var connectionMonitor = mock(ConnectionMonitor.class);
    return new Worker(
        client,
        properties,
        payloadReader,
        connectionMonitor,
        registry,
        List.of(customizer(Map.of(), JOB_TYPE)));
  }

  private static JobWorkerValueCustomizer customizer(
      final Map<String, CamundaClientJobWorkerProperties> overrides, final String defaultType) {
    final var clientProperties = new CamundaClientProperties();
    clientProperties.getWorker().getDefaults().setType(defaultType);
    clientProperties.getWorker().setOverride(overrides);
    return new PropertyBasedJobWorkerValueCustomizer(clientProperties);
  }

  private double count(final WorkerMetricsDoc metric, final String... tags) {
    return registry.get(metric.getName()).tag("job_type", JOB_TYPE).tags(tags).counter().count();
  }

  @SuppressWarnings("unchecked")
  private static void mockFailingPublish(final CamundaClient client) throws Exception {
    mockFailingPublish(client, new RuntimeException());
  }

  @SuppressWarnings("unchecked")
  private static void mockFailingPublish(final CamundaClient client, final Throwable cause)
      throws Exception {
    final var step1 = mock(PublishMessageCommandStep1.class);
    final var step2 = mock(PublishMessageCommandStep2.class);
    final var step3 = mock(PublishMessageCommandStep3.class);
    final CamundaFuture<PublishMessageResponse> future = mock(CamundaFuture.class);
    when(client.newPublishMessageCommand()).thenReturn(step1);
    when(step1.messageName(MESSAGE_NAME)).thenReturn(step2);
    when(step2.correlationKey(CORRELATION_KEY_VALUE)).thenReturn(step3);
    when(step3.send()).thenReturn(future);
    when(future.get(anyLong(), org.mockito.ArgumentMatchers.any(TimeUnit.class)))
        .thenThrow(new ExecutionException("simulated publish failure", cause));
  }

  @SuppressWarnings("unchecked")
  private static void mockSuccessfulPublish(final CamundaClient client) throws Exception {
    final var step1 = mock(PublishMessageCommandStep1.class);
    final var step2 = mock(PublishMessageCommandStep2.class);
    final var step3 = mock(PublishMessageCommandStep3.class);
    final CamundaFuture<PublishMessageResponse> future = mock(CamundaFuture.class);
    when(client.newPublishMessageCommand()).thenReturn(step1);
    when(step1.messageName(MESSAGE_NAME)).thenReturn(step2);
    when(step2.correlationKey(CORRELATION_KEY_VALUE)).thenReturn(step3);
    when(step3.send()).thenReturn(future);
    when(future.get(anyLong(), org.mockito.ArgumentMatchers.any(TimeUnit.class)))
        .thenReturn(mock(PublishMessageResponse.class));
  }

  private static JobClient mockFailingCompleteJob(final Throwable failure) {
    final var jobClient = mock(JobClient.class);
    final var completion = new HttpCamundaFuture<CompleteJobResponse>();
    completion.completeExceptionally(failure);
    when(mockCompleteJob(jobClient).send()).thenReturn(completion);
    return jobClient;
  }

  private static CompleteJobCommandStep1 mockCompleteJob(final JobClient jobClient) {
    final var completeStep = mock(CompleteJobCommandStep1.class);
    final var future = new HttpCamundaFuture<CompleteJobResponse>();
    future.complete(null);
    when(jobClient.newCompleteCommand(anyLong())).thenReturn(completeStep);
    when(completeStep.variables(anyString())).thenReturn(completeStep);
    when(completeStep.send()).thenReturn(future);
    return completeStep;
  }
}
