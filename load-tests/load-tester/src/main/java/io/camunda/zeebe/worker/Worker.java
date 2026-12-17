/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.worker;

import io.camunda.client.CamundaClient;
import io.camunda.client.annotation.JobWorker;
import io.camunda.client.annotation.customizer.JobWorkerValueCustomizer;
import io.camunda.client.annotation.value.JobWorkerValue;
import io.camunda.client.annotation.value.SourceAware.GeneratedFromMethodInfo;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.spring.properties.MultiCamundaClientProperties;
import io.camunda.zeebe.config.ConfigSummary;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.config.WorkerProperties;
import io.camunda.zeebe.metrics.ConnectionMonitor;
import io.camunda.zeebe.metrics.StarterMetricsDoc.StarterMetricKeyNames;
import io.camunda.zeebe.metrics.WorkerMetricsDoc;
import io.camunda.zeebe.metrics.WorkerMetricsDoc.WorkerMetricKeyNames;
import io.camunda.zeebe.util.PayloadReader;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("worker")
public class Worker {

  private static final Logger LOGGER = LoggerFactory.getLogger(Worker.class);
  private static final Logger THROTTLED_LOGGER = new ThrottledLogger(LOGGER, Duration.ofSeconds(5));
  private static final int REQUEST_FUTURES_CAPACITY = 10_000;

  private final CamundaClient client;
  private final MultiCamundaClientProperties clients;
  private final WorkerProperties workerCfg;
  private final String variables;
  private final BlockingQueue<Future<?>> requestFutures =
      new ArrayBlockingQueue<>(REQUEST_FUTURES_CAPACITY);
  private final ResponseChecker responseChecker;
  private final ConnectionMonitor connectionMonitor;
  private final WorkerResultMetrics resultMetrics;

  public Worker(
      final CamundaClient client,
      final MultiCamundaClientProperties clients,
      final LoadTesterProperties properties,
      final PayloadReader payloadReader,
      final ConnectionMonitor connectionMonitor,
      final MeterRegistry registry,
      final List<JobWorkerValueCustomizer> jobWorkerValueCustomizers) {
    this.client = client;
    this.clients = clients;
    final var jobType = resolveJobType(jobWorkerValueCustomizers);
    workerCfg = properties.getWorker();
    variables = payloadReader.readPayload(workerCfg.getPayloadPath());
    resultMetrics = new WorkerResultMetrics(registry, jobType, requestFutures);

    // Static values, registered early so they are available even if the client never connects.
    Gauge.builder(WorkerMetricsDoc.CLIENT_INFO.getName(), () -> 1)
        .description(WorkerMetricsDoc.CLIENT_INFO.getDescription())
        .tag(StarterMetricKeyNames.NAME.asString(), "worker")
        .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
        .tag(
            WorkerMetricKeyNames.COMPLETION_DELAY.asString(),
            workerCfg.getCompletionDelay().toString())
        .tag(
            WorkerMetricKeyNames.SEND_MESSAGE.asString(), String.valueOf(workerCfg.isSendMessage()))
        .register(registry);
    responseChecker = new ResponseChecker(requestFutures, resultMetrics);
    this.connectionMonitor = connectionMonitor;
  }

  // The subscription is created after this bean, so the type is resolved by running the same
  // customizers on a value shaped like the one the annotation processor builds for handleJob.
  static String resolveJobType(final List<JobWorkerValueCustomizer> customizers) {
    final var value = new JobWorkerValue();
    value.setType(new GeneratedFromMethodInfo<>("handleJob"));
    value.setName(new GeneratedFromMethodInfo<>("worker#handleJob"));
    customizers.forEach(customizer -> customizer.customize(value));
    return value.getType().value();
  }

  @PostConstruct
  void logConfigAndAwaitTopology() {
    responseChecker.start();
    // Before the wait, which lasts forever when the cluster cannot be reached or authenticated
    // against: that is when the configured addresses and settings are needed most.
    ConfigSummary.logSafely(this::describeConfig);
    connectionMonitor.awaitAndPrintTopology();
  }

  String describeConfig() {
    return ConfigSummary.of("Worker config")
        .add("completionDelay", workerCfg.getCompletionDelay())
        .add("sendMessage", workerCfg.isSendMessage())
        .add("messageName", workerCfg.getMessageName())
        .add("correlationKeyVariable", workerCfg.getCorrelationKeyVariableName())
        .add("payloadPath", workerCfg.getPayloadPath())
        .clients(clients)
        .toString();
  }

  @PreDestroy
  void shutdown() {
    // ResponseChecker extends Thread with a default (non-daemon) factory, so without
    // an explicit close() it keeps the JVM alive after the Spring context stops —
    // tests appear to pass but the forked process never exits on IDE runners.
    responseChecker.close();
    try {
      responseChecker.join(Duration.ofSeconds(5).toMillis());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @JobWorker(autoComplete = false)
  public void handleJob(final JobClient jobClient, final ActivatedJob job) {
    final long startHandlingTime = System.currentTimeMillis();

    if (workerCfg.isSendMessage()) {
      final var correlationKey =
          job.getVariable(workerCfg.getCorrelationKeyVariableName()).toString();

      final boolean messagePublishedSuccessfully = publishMessage(correlationKey);
      if (!messagePublishedSuccessfully) {
        // Instead of failing the job, we simply let the job time out, so someone else has to
        // pick up the job later. This might delay the individual process instance, but overall it
        // has a lesser impact, as we can work on a different job in the meantime, keeping up the
        // throughput.
        //
        // It might be that one partition has currently some struggle due to restarts or role
        // changes, chances are low that this affects all partitions.
        //
        // This might cause issues for the current job to publish a message, but we are sending
        // messages via correlation key,   based on the process instance payload.
        //
        // On the next job/message published the chances are (partition count - 1 / partition
        // count) that we hit another partition where it works without issues.
        //
        // Apply the same completion delay as the success path before returning. Without it the
        // handler returns immediately, the client re-polls at full speed, and we keep hammering
        // the struggling partition, defeating the time-out-and-retry strategy above.
        addDelayToCompletion(workerCfg.getCompletionDelay().toMillis(), startHandlingTime);
        return;
      }
    }

    final var command = jobClient.newCompleteCommand(job.getKey()).variables(variables);
    addDelayToCompletion(workerCfg.getCompletionDelay().toMillis(), startHandlingTime);
    if (!requestFutures.offer(command.send())) {
      // Non-blocking: if the response-check queue is saturated, drop tracking for this
      // completion rather than stalling the job handler thread (which would cascade into
      // broker timeouts). We lose visibility into its eventual result — log throttled so
      // the operator can notice sustained backpressure without flooding the log.
      resultMetrics.recordTrackingDropped();
      THROTTLED_LOGGER.warn(
          "Completion-response queue full (capacity: {}); dropping future tracking",
          REQUEST_FUTURES_CAPACITY);
    }
  }

  private boolean publishMessage(final String correlationKey) {
    final var messageName = workerCfg.getMessageName();

    LOGGER.debug("Publish message '{}' with correlation key '{}'", messageName, correlationKey);
    final var messageSendFuture =
        client
            .newPublishMessageCommand()
            .messageName(messageName)
            .correlationKey(correlationKey)
            .send();

    try {
      messageSendFuture.get(10, TimeUnit.SECONDS);
      resultMetrics.recordMessagePublication();
      return true;
    } catch (final Exception ex) {
      resultMetrics.recordMessagePublication(ex);
      THROTTLED_LOGGER.error(
          "Exception on publishing a message with name {} and correlationKey {}",
          messageName,
          correlationKey,
          ex);
      return false;
    }
  }

  private static void addDelayToCompletion(
      final long completionDelay, final long startHandlingTime) {
    try {
      final var elapsedTime = System.currentTimeMillis() - startHandlingTime;
      if (elapsedTime < completionDelay) {
        final long sleepTime = completionDelay - elapsedTime;
        LOGGER.debug("Sleep for {} ms", sleepTime);
        Thread.sleep(sleepTime);
      } else {
        LOGGER.debug(
            "Skip sleep. Elapsed time {} is larger than {} completion delay.",
            elapsedTime,
            completionDelay);
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      THROTTLED_LOGGER.error(
          "Interrupted during completion delay sleep of {} ms", completionDelay, e);
    } catch (final Exception e) {
      THROTTLED_LOGGER.error("Exception on sleep with completion delay {}", completionDelay, e);
    }
  }
}
