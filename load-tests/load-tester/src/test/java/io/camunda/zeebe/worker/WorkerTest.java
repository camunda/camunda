/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.annotation.customizer.JobWorkerValueCustomizer;
import io.camunda.client.api.CamundaFuture;
import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.command.CompleteJobCommandStep1;
import io.camunda.client.api.command.PublishMessageCommandStep1;
import io.camunda.client.api.command.PublishMessageCommandStep1.PublishMessageCommandStep2;
import io.camunda.client.api.command.PublishMessageCommandStep1.PublishMessageCommandStep3;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.response.PublishMessageResponse;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.spring.properties.CamundaClientJobWorkerProperties;
import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.MultiCamundaClientProperties;
import io.camunda.client.spring.properties.PropertyBasedJobWorkerValueCustomizer;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.config.WorkerProperties;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import io.camunda.zeebe.metrics.WorkerMetricsDoc;
import io.camunda.zeebe.util.PayloadReader;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class WorkerTest {

  private static final String JOB_TYPE = "test-task";
  private static final String SECRET = "s3cr3t-sentinel";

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
    assertThat(publications("failure", "http_503")).isEqualTo(1.0);
    assertThat(publications("success", null)).isZero();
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
    assertThat(publications("success", null)).isEqualTo(1.0);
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

  @Test
  void shouldDescribeWorkerAndClientSettingsWithoutSecrets() {
    // given
    final var clientProperties = new CamundaClientProperties();
    clientProperties.setMaxHttpConnections(100);
    clientProperties.setExecutionThreads(10);
    clientProperties.getAuth().setClientSecret(SECRET);
    clientProperties.getAuth().setPassword(SECRET);
    final var clients =
        new MultiCamundaClientProperties(Map.of("default", clientProperties), "default");
    final var worker =
        newWorker(
            mock(CamundaClient.class),
            sendMessageProperties(),
            clients,
            mock(ConnectionMonitor.class));

    // when
    final var line = worker.describeConfig();

    // then — the fields of the existing line come first, unchanged, followed by the client
    assertThat(line)
        .startsWith(
            "Worker config: completionDelay=PT0.25S, sendMessage=true, "
                + "messageName=messageName, correlationKeyVariable=correlationKey-var, "
                + "payloadPath=bpmn/big_payload.json, clients=[default{")
        .contains("maxHttpConnections=100", "executionThreads=10")
        .doesNotContain(SECRET);
  }

  @Test
  void shouldLogTheConfigurationBeforeWaitingForTheCluster() {
    // given
    final var connectionMonitor = mock(ConnectionMonitor.class);
    final var clients =
        new MultiCamundaClientProperties(
            Map.of("default", new CamundaClientProperties()), "default");
    final var worker =
        spy(
            newWorker(
                mock(CamundaClient.class), new WorkerProperties(), clients, connectionMonitor));

    try {
      // when
      worker.logConfigAndAwaitTopology();

      // then — the wait lasts forever when the cluster cannot be reached
      final var inOrder = inOrder(worker, connectionMonitor);
      inOrder.verify(worker).describeConfig();
      inOrder.verify(connectionMonitor).awaitAndPrintTopology();
    } finally {
      worker.shutdown();
    }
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

  private Worker newWorker(final CamundaClient client, final WorkerProperties workerProps) {
    return newWorker(
        client,
        workerProps,
        new MultiCamundaClientProperties(
            Map.of("default", new CamundaClientProperties()), "default"),
        mock(ConnectionMonitor.class));
  }

  private Worker newWorker(
      final CamundaClient client,
      final WorkerProperties workerProps,
      final MultiCamundaClientProperties clients,
      final ConnectionMonitor connectionMonitor) {
    final var properties = new LoadTesterProperties();
    properties.setWorker(workerProps);
    final var payloadReader = mock(PayloadReader.class);
    when(payloadReader.readPayload(anyString())).thenReturn("{}");
    return new Worker(
        client,
        clients,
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

  private double publications(final String outcome, final String error) {
    final var counter =
        registry
            .find(WorkerMetricsDoc.MESSAGE_PUBLICATIONS.getName())
            .tag("outcome", outcome)
            .tags(error == null ? Tags.empty() : Tags.of("error", error))
            .counter();
    return counter == null ? 0.0 : counter.count();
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

  @SuppressWarnings("unchecked")
  private static CompleteJobCommandStep1 mockCompleteJob(final JobClient jobClient) {
    final var completeStep = mock(CompleteJobCommandStep1.class);
    final CamundaFuture<Object> future = mock(CamundaFuture.class);
    when(jobClient.newCompleteCommand(anyLong())).thenReturn(completeStep);
    when(completeStep.variables(anyString())).thenReturn(completeStep);
    when(completeStep.send()).thenReturn((CamundaFuture) future);
    return completeStep;
  }
}
