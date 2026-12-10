/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.suspender;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.BatchOperationState;
import io.camunda.client.api.search.response.BatchOperation;
import io.camunda.zeebe.config.DefinitionSuspenderProperties;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.starter.StarterFinished;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Suspends and resumes a whole process definition with many running instances, while the starter's
 * workload keeps running, to measure how long the instance batch operations take and how much they
 * slow down the unrelated workload.
 *
 * <p>Each cycle:
 *
 * <ol>
 *   <li>creates {@code instance-count} instances of a dedicated target process at {@code
 *       fill-rate}; each waits on a timer whose due date is set per instance,
 *   <li>waits until secondary storage shows the newest instance of every partition, because the
 *       batch operation reads its items from there,
 *   <li>suspends the definition (with its instances, unless {@code include-process-instances} is
 *       off) and waits for the batch operation to finish,
 *   <li>holds, then resumes the same way, then settles.
 * </ol>
 *
 * <p>The timers come due {@code timer-offset} after the planned suspend, spread evenly over {@code
 * timer-spread}. An offset inside the hold makes them come due while the instances are suspended,
 * so resume drains their buffered triggers (S2); an offset after the cycle lets the instances
 * complete on their own once it is over (S1). With {@code suspend-enabled} off, the cycle runs the
 * same way without suspending anything: the baseline arm.
 */
@Component
@Profile("starter")
@ConditionalOnProperty(name = "load-tester.definition-suspender.enabled", havingValue = "true")
public class DefinitionSuspensionMeter implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(DefinitionSuspensionMeter.class);
  private static final Logger THROTTLED_LOGGER = new ThrottledLogger(LOG, Duration.ofSeconds(5));
  private static final Set<BatchOperationState> FINISHED_STATES =
      EnumSet.of(
          BatchOperationState.COMPLETED,
          BatchOperationState.PARTIALLY_COMPLETED,
          BatchOperationState.CANCELED,
          BatchOperationState.FAILED);

  private final MeterRegistry registry;
  private final ScheduledExecutorService executor;
  private final CamundaClient client;
  private final CamundaClient queryClient;
  private final DefinitionSuspenderProperties cfg;

  private final AtomicInteger phase = new AtomicInteger(Phase.IDLE.ordinal());
  private final Map<String, AtomicLong> batchItems = new ConcurrentHashMap<>();
  private Counter createdInstances;
  private Counter fillErrors;
  private Counter visibilityTimeouts;
  private Counter batchTimeouts;
  private Timer visibilityLag;
  private Timer suspendDelay;

  /**
   * Creates the instances through the main client, like the starter. Suspend, resume and every read
   * go through the query client, so the starter's backpressure doesn't delay them.
   */
  @Autowired
  public DefinitionSuspensionMeter(
      final MeterRegistry registry,
      final CamundaClient client,
      @Qualifier("queryCamundaClient") final CamundaClient queryClient,
      final LoadTesterProperties properties) {
    this(
        registry,
        Executors.newSingleThreadScheduledExecutor(),
        client,
        queryClient,
        properties.getDefinitionSuspender());
  }

  /** For tests that run the meter without Spring. */
  public DefinitionSuspensionMeter(
      final MeterRegistry registry,
      final ScheduledExecutorService executor,
      final CamundaClient client,
      final CamundaClient queryClient,
      final DefinitionSuspenderProperties cfg) {
    this.registry = registry;
    this.executor = executor;
    this.client = client;
    this.queryClient = queryClient;
    this.cfg = cfg;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    registerMetrics();
    LOG.info(
        "Starting definition suspension meter: processId={}, instances={}, fillRate={}/s, "
            + "suspendEnabled={}, includeProcessInstances={}, hold={}, timerOffset={}, "
            + "timerSpread={}, settle={}, cycleGap={}",
        cfg.getProcessId(),
        cfg.getInstanceCount(),
        cfg.getFillRate(),
        cfg.isSuspendEnabled(),
        cfg.isIncludeProcessInstances(),
        cfg.getHoldDuration(),
        cfg.getTimerOffset(),
        cfg.getTimerSpread(),
        cfg.getSettle(),
        cfg.getCycleGap());
    client.newDeployResourceCommand().addResourceFromClasspath(cfg.getBpmnPath()).send().join();
    resumeLeftoverSuspension();
    executor.scheduleWithFixedDelay(
        this::cycle, 0, cfg.getCycleGap().toMillis(), TimeUnit.MILLISECONDS);
  }

  /**
   * The timer due date of the instance with the given index: {@code firstDue} plus its share of
   * {@code spread}, so the timers of {@code count} instances come due evenly over the spread.
   */
  static String timerDate(
      final Instant firstDue, final Duration spread, final int index, final int count) {
    final long offsetMillis = count <= 1 ? 0 : spread.toMillis() * index / (count - 1);
    return firstDue.plusMillis(offsetMillis).atOffset(ZoneOffset.UTC).toString();
  }

  private void registerMetrics() {
    Gauge.builder("definition_suspender_phase", phase, AtomicInteger::get)
        .description(
            "Current cycle phase: 0 idle, 1 filling, 2 waiting for visibility, 3 suspending, "
                + "4 holding, 5 resuming, 6 settling")
        .register(registry);
    createdInstances =
        Counter.builder("definition_suspender_created_instances_total")
            .description("Target instances created")
            .register(registry);
    fillErrors =
        Counter.builder("definition_suspender_fill_errors_total")
            .description("Target instances that could not be created")
            .register(registry);
    visibilityTimeouts =
        Counter.builder("definition_suspender_visibility_timeouts_total")
            .description("Cycles that suspended before secondary storage showed every instance")
            .register(registry);
    batchTimeouts =
        Counter.builder("definition_suspender_batch_timeouts_total")
            .description("Batch operations that did not finish within batch-timeout")
            .register(registry);
    visibilityLag =
        Timer.builder("definition_suspender_visibility_lag")
            .description("Time from the last created instance until secondary storage shows it")
            .register(registry);
    suspendDelay =
        Timer.builder("definition_suspender_suspend_delay")
            .description(
                "How much later than planned the suspend was sent; the timers don't move with it")
            .register(registry);
  }

  /**
   * A run that stopped between suspend and resume leaves the definition suspended, and then every
   * creation of the next run is rejected. Instances it suspended stay suspended.
   */
  private void resumeLeftoverSuspension() {
    try {
      queryClient
          .newResumeProcessDefinitionCommand()
          .processDefinitionId(cfg.getProcessId())
          .send()
          .join();
    } catch (final Exception e) {
      LOG.warn("Could not resume leftover suspension of '{}'", cfg.getProcessId(), e);
    }
  }

  private void cycle() {
    try {
      runCycle();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (final Exception e) {
      // an exception escaping to the executor cancels all further cycles
      LOG.warn("Definition suspend/resume cycle failed", e);
    } finally {
      phase.set(Phase.IDLE.ordinal());
    }
  }

  private void runCycle() throws InterruptedException {
    final Instant plannedSuspend =
        Instant.now().plus(cfg.getFillDuration()).plus(cfg.getFillMargin());
    final Instant firstTimerDue = plannedSuspend.plus(cfg.getTimerOffset());

    phase.set(Phase.FILLING.ordinal());
    final Set<Long> newestPerPartition = fill(firstTimerDue);

    phase.set(Phase.WAITING_FOR_VISIBILITY.ordinal());
    awaitVisible(newestPerPartition);
    sleepUntil(plannedSuspend);

    final Instant suspendAt = Instant.now();
    final Duration delay = Duration.between(plannedSuspend, suspendAt);
    suspendDelay.record(delay);
    if (delay.compareTo(Duration.ofSeconds(5)) > 0) {
      LOG.warn(
          "Suspending {} later than planned; the timers still come due from {}, raise fill-margin",
          delay,
          firstTimerDue);
    }

    if (cfg.isSuspendEnabled()) {
      phase.set(Phase.SUSPENDING.ordinal());
      suspend();
    }
    phase.set(Phase.HOLDING.ordinal());
    sleepUntil(suspendAt.plus(cfg.getHoldDuration()));
    if (cfg.isSuspendEnabled()) {
      phase.set(Phase.RESUMING.ordinal());
      resume();
    }
    phase.set(Phase.SETTLING.ordinal());
    sleep(cfg.getSettle());
  }

  /**
   * Creates the target instances at the fill rate, with at most {@code fill-max-in-flight} requests
   * open, and returns the newest instance key of each partition.
   */
  private Set<Long> fill(final Instant firstTimerDue) throws InterruptedException {
    final int count = cfg.getInstanceCount();
    final long nanosPerInstance = TimeUnit.SECONDS.toNanos(1) / Math.max(1, cfg.getFillRate());
    final Semaphore inFlight = new Semaphore(cfg.getFillMaxInFlight());
    final Map<Integer, Long> newest = new ConcurrentHashMap<>();

    long next = System.nanoTime();
    for (int i = 0; i < count; i++) {
      final long wait = next - System.nanoTime();
      if (wait > 0) {
        TimeUnit.NANOSECONDS.sleep(wait);
      }
      next += nanosPerInstance;
      inFlight.acquire();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(cfg.getProcessId())
          .latestVersion()
          .variables(Map.of("timerDate", timerDate(firstTimerDue, cfg.getTimerSpread(), i, count)))
          .send()
          .whenComplete(
              (event, error) -> {
                inFlight.release();
                if (error != null) {
                  fillErrors.increment();
                  THROTTLED_LOGGER.warn("Failed to create target instance", error);
                  return;
                }
                createdInstances.increment();
                final long key = event.getProcessInstanceKey();
                newest.merge(Protocol.decodePartitionId(key), key, Math::max);
              });
    }
    inFlight.acquire(cfg.getFillMaxInFlight());
    inFlight.release(cfg.getFillMaxInFlight());
    LOG.info("Created target instances; newest per partition: {}", newest);
    return new HashSet<>(newest.values());
  }

  /**
   * Waits until secondary storage shows the given instances. A partition exports in order, so its
   * newest instance being visible means all of its instances are.
   */
  private void awaitVisible(final Set<Long> keys) throws InterruptedException {
    final long startNanos = System.nanoTime();
    final Instant deadline = Instant.now().plus(cfg.getVisibilityTimeout());
    final Set<Long> missing = new HashSet<>(keys);
    while (!missing.isEmpty()) {
      missing.removeIf(this::isVisible);
      if (missing.isEmpty()) {
        break;
      }
      if (Instant.now().isAfter(deadline)) {
        visibilityTimeouts.increment();
        LOG.warn(
            "Instances {} not visible after {}; the batch operation will miss some instances",
            missing,
            cfg.getVisibilityTimeout());
        return;
      }
      sleep(cfg.getBatchPollInterval());
    }
    visibilityLag.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
  }

  private boolean isVisible(final long processInstanceKey) {
    try {
      return !queryClient
          .newProcessInstanceSearchRequest()
          .filter(f -> f.processInstanceKey(processInstanceKey))
          .send()
          .join()
          .items()
          .isEmpty();
    } catch (final Exception e) {
      THROTTLED_LOGGER.warn("Failed to search for instance {}", processInstanceKey, e);
      return false;
    }
  }

  private void suspend() throws InterruptedException {
    runOperation(
        "suspend",
        () ->
            queryClient
                .newSuspendProcessDefinitionCommand()
                .processDefinitionId(cfg.getProcessId())
                .includeProcessInstances(cfg.isIncludeProcessInstances())
                .send()
                .join()
                .getBatchOperationKey());
  }

  private void resume() throws InterruptedException {
    runOperation(
        "resume",
        () ->
            queryClient
                .newResumeProcessDefinitionCommand()
                .processDefinitionId(cfg.getProcessId())
                .includeProcessInstances(cfg.isIncludeProcessInstances())
                .send()
                .join()
                .getBatchOperationKey());
  }

  /**
   * Sends the suspend or resume command, records its latency, and waits for its batch operation, if
   * any, to finish.
   */
  private void runOperation(final String operation, final Supplier<String> command)
      throws InterruptedException {
    final long startNanos = System.nanoTime();
    final String batchOperationKey;
    try {
      batchOperationKey = command.get();
    } catch (final Exception e) {
      Counter.builder("definition_suspender_errors_total")
          .description("Suspend or resume commands that failed")
          .tag("op", operation)
          .register(registry)
          .increment();
      LOG.warn("Failed to {} '{}'", operation, cfg.getProcessId(), e);
      return;
    }
    timer("definition_suspender_command_duration", "Latency of the command", operation)
        .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    if (batchOperationKey != null) {
      awaitBatchOperation(operation, batchOperationKey, startNanos);
    }
  }

  private void awaitBatchOperation(
      final String operation, final String batchOperationKey, final long startNanos)
      throws InterruptedException {
    final Instant deadline = Instant.now().plus(cfg.getBatchTimeout());
    while (Instant.now().isBefore(deadline)) {
      final BatchOperation batch = fetchBatchOperation(batchOperationKey);
      if (batch != null && FINISHED_STATES.contains(batch.getStatus())) {
        recordBatchOperation(operation, batch, startNanos);
        return;
      }
      sleep(cfg.getBatchPollInterval());
    }
    batchTimeouts.increment();
    LOG.warn(
        "The {} batch operation {} did not finish within {}",
        operation,
        batchOperationKey,
        cfg.getBatchTimeout());
  }

  /** Returns null until the batch operation is created and exported, which follows the command. */
  private BatchOperation fetchBatchOperation(final String batchOperationKey) {
    try {
      return queryClient.newBatchOperationGetRequest(batchOperationKey).send().join();
    } catch (final Exception e) {
      THROTTLED_LOGGER.debug("Batch operation {} not available yet", batchOperationKey, e);
      return null;
    }
  }

  private void recordBatchOperation(
      final String operation, final BatchOperation batch, final long startNanos) {
    timer(
            "definition_suspender_batch_duration",
            "Time from sending the command until the batch operation shows as finished",
            operation)
        .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    if (batch.getStartDate() != null && batch.getEndDate() != null) {
      timer(
              "definition_suspender_batch_engine_duration",
              "Start to end date of the batch operation as the engine reports it",
              operation)
          .record(Duration.between(batch.getStartDate(), batch.getEndDate()));
    }
    setBatchItems(operation, "total", batch.getOperationsTotalCount());
    setBatchItems(operation, "completed", batch.getOperationsCompletedCount());
    setBatchItems(operation, "failed", batch.getOperationsFailedCount());
    LOG.info(
        "The {} batch operation {} finished as {}: {} items, {} completed, {} failed, from {} to {}",
        operation,
        batch.getBatchOperationKey(),
        batch.getStatus(),
        batch.getOperationsTotalCount(),
        batch.getOperationsCompletedCount(),
        batch.getOperationsFailedCount(),
        batch.getStartDate(),
        batch.getEndDate());
  }

  private void setBatchItems(final String operation, final String outcome, final Integer count) {
    batchItems
        .computeIfAbsent(
            operation + "/" + outcome,
            ignored -> {
              final var value = new AtomicLong();
              Gauge.builder("definition_suspender_batch_items", value, AtomicLong::get)
                  .description("Items of the last finished batch operation")
                  .tag("op", operation)
                  .tag("outcome", outcome)
                  .register(registry);
              return value;
            })
        .set(count == null ? 0 : count);
  }

  private Timer timer(final String name, final String description, final String operation) {
    return Timer.builder(name)
        .description(description)
        .tag("op", operation)
        .publishPercentiles(0.5, 0.95, 0.99)
        .register(registry);
  }

  private static void sleepUntil(final Instant until) throws InterruptedException {
    final long millis = Duration.between(Instant.now(), until).toMillis();
    if (millis > 0) {
      Thread.sleep(millis);
    }
  }

  private static void sleep(final Duration duration) throws InterruptedException {
    Thread.sleep(duration.toMillis());
  }

  @Override
  @EventListener(StarterFinished.class)
  public void close() {
    executor.shutdownNow();
  }

  /** Order matters: the phase gauge reports the ordinal. */
  enum Phase {
    IDLE,
    FILLING,
    WAITING_FOR_VISIBILITY,
    SUSPENDING,
    HOLDING,
    RESUMING,
    SETTLING
  }
}
