/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.suspender;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.api.worker.JobWorker;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts instances of the target through its start events while the meter suspends and resumes it,
 * to see how the start events are handed over between versions.
 *
 * <p>Publishes messages, broadcasts signals and evaluates conditions at {@code start-event-rate}
 * per second each; the model's timer start event fires on its own cycle. Each start event leads to
 * a service task of its own job type, and the worker records which version started the instance and
 * how long after the trigger. Before each suspend or resume, the meter names the version expected
 * to hold the start events afterwards; the first instance that version starts on a partition gives
 * the handover duration on that partition.
 */
final class StartEventProbe implements AutoCloseable {

  static final String MESSAGE_NAME = "definition-suspend-start-message";
  static final String SIGNAL_NAME = "definition-suspend-start-signal";
  static final String CONDITION_VARIABLE = "definitionSuspendStart";
  static final String JOB_TYPE_PREFIX = "definition-suspend-start-";
  static final List<String> TYPES = List.of("message", "signal", "conditional", "timer");

  private static final Logger LOG = LoggerFactory.getLogger(StartEventProbe.class);
  private static final Logger THROTTLED_LOGGER = new ThrottledLogger(LOG, Duration.ofSeconds(5));

  private final MeterRegistry registry;
  private final CamundaClient client;
  private final int rate;
  private final Duration messageTtl;
  private final List<Long> versionKeys;
  private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
  private final List<JobWorker> workers = new ArrayList<>();
  private final AtomicReference<Handover> handover = new AtomicReference<>();
  private final AtomicLong lastTimerStartNanos = new AtomicLong();
  private final Set<String> startedMessages = ConcurrentHashMap.newKeySet();
  private final Map<String, Counter> counters = new ConcurrentHashMap<>();
  private final Map<String, Timer> timers = new ConcurrentHashMap<>();

  StartEventProbe(
      final MeterRegistry registry,
      final CamundaClient client,
      final int rate,
      final Duration messageTtl,
      final List<Long> versionKeys) {
    this.registry = registry;
    this.client = client;
    this.rate = rate;
    this.messageTtl = messageTtl;
    this.versionKeys = List.copyOf(versionKeys);
  }

  void start() {
    for (final String type : TYPES) {
      workers.add(
          client
              .newWorker()
              .jobType(JOB_TYPE_PREFIX + type)
              .handler((jobClient, job) -> onStarted(type, jobClient, job))
              .timeout(Duration.ofSeconds(30))
              .open());
    }
    if (rate > 0) {
      final long periodMicros = TimeUnit.SECONDS.toMicros(1) / rate;
      executor.scheduleAtFixedRate(this::trigger, 0, periodMicros, TimeUnit.MICROSECONDS);
    }
    LOG.info(
        "Starting start event probe: {}/s per type over {} versions", rate, versionKeys.size());
  }

  /**
   * Marks that a suspend or resume is sent now, after which the given version should hold the start
   * events; -1 if no version should.
   */
  void expectHolder(final String operation, final long holderKey) {
    handover.set(
        new Handover(operation, holderKey, System.nanoTime(), ConcurrentHashMap.newKeySet()));
  }

  /**
   * The version label of a process definition key: v1 for the first deployed version, and so on.
   */
  static String versionLabel(final List<Long> versionKeys, final long processDefinitionKey) {
    final int index = versionKeys.indexOf(processDefinitionKey);
    return index < 0 ? "other" : "v" + (index + 1);
  }

  private void trigger() {
    final long sentAt = System.currentTimeMillis();
    final String id = UUID.randomUUID().toString();
    final Map<String, Object> variables = Map.of("sentAt", sentAt, "startId", id);
    send(
        "message",
        () ->
            client
                .newPublishMessageCommand()
                .messageName(MESSAGE_NAME)
                .correlationKey(id)
                .timeToLive(messageTtl)
                .variables(variables)
                .send()
                .toCompletableFuture());
    send(
        "signal",
        () ->
            client
                .newBroadcastSignalCommand()
                .signalName(SIGNAL_NAME)
                .variables(variables)
                .send()
                .toCompletableFuture());
    send(
        "conditional",
        () ->
            client
                .newEvaluateConditionalCommand()
                .variables(Map.of(CONDITION_VARIABLE, true, "sentAt", sentAt, "startId", id))
                .send()
                .toCompletableFuture()
                .thenAccept(
                    response -> {
                      if (response.getProcessInstances().isEmpty()) {
                        counter("definition_suspender_start_misses_total", "conditional")
                            .increment();
                      }
                    }));
  }

  private void send(final String type, final Supplier<CompletableFuture<?>> command) {
    counter("definition_suspender_start_triggers_total", type).increment();
    try {
      command
          .get()
          .whenComplete(
              (ignored, error) -> {
                if (error != null) {
                  counter("definition_suspender_start_trigger_errors_total", type).increment();
                  THROTTLED_LOGGER.warn("Failed to trigger the {} start event", type, error);
                }
              });
    } catch (final Exception e) {
      counter("definition_suspender_start_trigger_errors_total", type).increment();
      THROTTLED_LOGGER.warn("Failed to trigger the {} start event", type, e);
    }
  }

  private void onStarted(final String type, final JobClient jobClient, final ActivatedJob job) {
    final long now = System.nanoTime();
    final String version = versionLabel(versionKeys, job.getProcessDefinitionKey());
    Counter.builder("definition_suspender_start_events_total")
        .description("Instances started through a start event, by type and version")
        .tag("type", type)
        .tag("version", version)
        .register(registry)
        .increment();

    final Map<String, Object> variables = job.getVariablesAsMap();
    if (variables.get("sentAt") instanceof final Number sentAt) {
      timer(
              "definition_suspender_start_latency",
              "Time from trigger until the job is activated",
              type)
          .record(Duration.ofMillis(Math.max(0, System.currentTimeMillis() - sentAt.longValue())));
    }
    if ("message".equals(type)
        && variables.get("startId") instanceof final String startId
        && !startedMessages.add(startId)) {
      counter("definition_suspender_start_duplicates_total", type).increment();
    }
    if ("timer".equals(type)) {
      final long previous = lastTimerStartNanos.getAndSet(now);
      if (previous != 0) {
        timer("definition_suspender_timer_start_interval", "Time between timer starts", type)
            .record(now - previous, TimeUnit.NANOSECONDS);
      }
    }

    final Handover current = handover.get();
    final int partition = Protocol.decodePartitionId(job.getProcessInstanceKey());
    if (current != null
        && current.holderKey() == job.getProcessDefinitionKey()
        && current.recorded().add(type + "/" + partition)) {
      Timer.builder("definition_suspender_handover_duration")
          .description(
              "Per partition: time from the command until the expected version starts an instance")
          .tag("op", current.operation())
          .tag("type", type)
          .register(registry)
          .record(now - current.sentNanos(), TimeUnit.NANOSECONDS);
    }

    jobClient
        .newCompleteCommand(job)
        .send()
        .whenComplete(
            (ignored, error) -> {
              if (error != null) {
                THROTTLED_LOGGER.warn("Failed to complete the {} start job", type, error);
              }
            });
  }

  private Counter counter(final String name, final String type) {
    return counters.computeIfAbsent(
        name + "/" + type, k -> Counter.builder(name).tag("type", type).register(registry));
  }

  private Timer timer(final String name, final String description, final String type) {
    return timers.computeIfAbsent(
        name + "/" + type,
        k -> Timer.builder(name).description(description).tag("type", type).register(registry));
  }

  @Override
  public void close() {
    executor.shutdownNow();
    workers.forEach(JobWorker::close);
  }

  private record Handover(String operation, long holderKey, long sentNanos, Set<String> recorded) {}
}
