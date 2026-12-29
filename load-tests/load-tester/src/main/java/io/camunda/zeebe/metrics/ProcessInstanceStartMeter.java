/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.metrics.PendingInstances.PendingInstance;
import io.camunda.zeebe.metrics.StarterMetricsDoc.StarterMetricKeyNames;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.starter.ProcessInstanceCreator;
import io.camunda.zeebe.starter.StarterFinished;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@NullMarked
@Component
@Profile("starter")
@ConditionalOnProperty(
    name = "load-tester.monitor-data-availability",
    havingValue = "true",
    matchIfMissing = true)
public class ProcessInstanceStartMeter implements AutoCloseable {
  /**
   * Maximum number of pending process instance keys sent per availability check. A search returns
   * at most one page of instances, so sending more keys than fit on a page only inflates the query
   * cost (see https://github.com/camunda/camunda/issues/65373) without answering them. The search
   * in {@code searchStartedInstances} uses it as its page limit.
   */
  public static final int AVAILABILITY_CHECK_BATCH_SIZE = 2500;

  private static final long MAX_DURATION = Duration.ofSeconds(90).toNanos();
  private static final Logger LOG = LoggerFactory.getLogger(ProcessInstanceStartMeter.class);

  private final ConcurrentHashMap<Integer, Timer> partitionToTimerMap;
  private final ConcurrentHashMap<Integer, Counter> partitionToTimedOutCounterMap;
  private final PendingInstances pendingInstances;
  private final ScheduledExecutorService piCheckExecutorService;
  private final AvailabilityChecker availabilityChecker;
  private final MeterRegistry registry;
  private final Duration availabilityCheckInterval;
  private final Clock clock;
  private final Timer dataAvailabilityQueryDurationTimer;
  private final Counter fullPageCounter;

  @Autowired
  public ProcessInstanceStartMeter(
      final MeterRegistry meterRegistry,
      final LoadTesterProperties properties,
      @Qualifier("queryCamundaClient") final CamundaClient queryClient,
      final ProcessInstanceCreator processInstanceCreator) {
    this(
        System::nanoTime,
        meterRegistry,
        Executors.newScheduledThreadPool(1),
        properties.getMonitorDataAvailabilityInterval(),
        InstanceSampler.forRate(
            properties.getStarter().getRatePerSecond(),
            properties.getMonitorDataAvailabilitySamplingPercentage()),
        startedInstances -> searchStartedInstances(queryClient, startedInstances));
    processInstanceCreator.addStartListener(this::recordProcessInstanceStart);
  }

  // Could be merged with the constructor above if the clock, the executor and the
  // availability checker were beans.
  public ProcessInstanceStartMeter(
      final Clock clock,
      final MeterRegistry meterRegistry,
      final ScheduledExecutorService scheduledExecutorService,
      final Duration availabilityCheckInterval,
      final AvailabilityChecker availabilityChecker) {
    this(
        clock,
        meterRegistry,
        scheduledExecutorService,
        availabilityCheckInterval,
        InstanceSampler.everyInstance(),
        availabilityChecker);
  }

  public ProcessInstanceStartMeter(
      final Clock clock,
      final MeterRegistry meterRegistry,
      final ScheduledExecutorService scheduledExecutorService,
      final Duration availabilityCheckInterval,
      final InstanceSampler sampler,
      final AvailabilityChecker availabilityChecker) {
    this.clock = clock;
    registry = meterRegistry;
    partitionToTimerMap = new ConcurrentHashMap<>();
    partitionToTimedOutCounterMap = new ConcurrentHashMap<>();
    pendingInstances = new PendingInstances(sampler);
    piCheckExecutorService = scheduledExecutorService;
    dataAvailabilityQueryDurationTimer =
        MicrometerUtil.buildTimer(StarterLatencyMetricsDoc.DATA_AVAILABILITY_QUERY_DURATION)
            .register(registry);
    fullPageCounter =
        Counter.builder(StarterLatencyMetricsDoc.DATA_AVAILABILITY_FULL_PAGE.getName())
            .description(StarterLatencyMetricsDoc.DATA_AVAILABILITY_FULL_PAGE.getDescription())
            .register(registry);
    this.availabilityCheckInterval = availabilityCheckInterval;
    this.availabilityChecker = availabilityChecker;
    MicrometerUtil.buildGauge(
            StarterLatencyMetricsDoc.PENDING_PROCESS_INSTANCES, pendingInstances::size)
        .register(registry);
    MicrometerUtil.buildGauge(
            StarterLatencyMetricsDoc.SAMPLING_PERCENTAGE, sampler::samplingPercentage)
        .register(registry);
  }

  /** Starts the periodic checking for process instance availability. */
  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    scheduleCheck(availabilityCheckInterval.toMillis());
  }

  private static CompletionStage<List<Long>> searchStartedInstances(
      final CamundaClient queryClient, final List<Long> startedInstances) {
    return queryClient
        .newProcessInstanceSearchRequest()
        .filter((f) -> f.processInstanceKey(key -> key.in(startedInstances)))
        .sort(s -> s.startDate().asc())
        .page(p -> p.limit(AVAILABILITY_CHECK_BATCH_SIZE))
        .send()
        .thenApply(
            response ->
                response.items().stream().map(ProcessInstance::getProcessInstanceKey).toList());
  }

  private void scheduleCheck(final long delay) {
    piCheckExecutorService.schedule(
        () -> {
          try {
            checkForProcessInstances();
          } catch (final Exception e) {
            LOG.error("Failed to check process instances. Will retry...", e);
            rescheduleCheck(0);
          }
        },
        delay,
        TimeUnit.MILLISECONDS);
  }

  /**
   * Reschedule the process instance check with a delay computed based on the elapsed time, which is
   * recorded for the previous query duration (in nanoseconds).
   *
   * <p>If the query already took longer then the check interval, we immediately retrigger the
   * check.
   *
   * @param elapsedTime the elapsed time (duration) of the previous query in nanosecond
   */
  private void rescheduleCheck(final long elapsedTime) {
    // We only reschedule another check AFTER the previous is done
    // This is to avoid multiple queries running at the same time, with quering the same
    // data. Especially if the response takes longer than our schedule interval there is no
    // point in running again in between.
    // If responses are slow - we will time out the active instances eventually
    final var nextDelay =
        TimeUnit.NANOSECONDS.toMillis(elapsedTime) > availabilityCheckInterval.toMillis()
            ? 0
            : availabilityCheckInterval.toMillis() - TimeUnit.NANOSECONDS.toMillis(elapsedTime);
    scheduleCheck(nextDelay);
  }

  /** Stops the periodic checking for process instance availability. */
  public void stop() {
    close();
  }

  @Override
  @EventListener(StarterFinished.class)
  public void close() {
    piCheckExecutorService.shutdownNow();
  }

  private void checkForProcessInstances() {
    final var batchKeys = pendingInstances.oldestKeys(AVAILABILITY_CHECK_BATCH_SIZE);
    if (batchKeys.isEmpty()) {
      LOG.trace("No instances awaiting, skip check for process instances.");
      rescheduleCheck(0);
      return;
    }

    LOG.trace(
        "Current instances awaiting {}, checking {}", pendingInstances.size(), batchKeys.size());
    final var startQueryTime = clock.getNanos();
    findAvailableInstances(batchKeys)
        .whenCompleteAsync(
            (availableInstances, error) -> {
              final var endQueryTime = clock.getNanos();
              final long duration = endQueryTime - startQueryTime;
              dataAvailabilityQueryDurationTimer.record(duration, TimeUnit.NANOSECONDS);

              // The reschedule must always run, or the meter silently stops. Processing and
              // cleanup are guarded separately, so a response that keeps failing to process
              // cannot stop stale instances from being evicted.
              boolean checkAgainImmediately = false;
              try {
                try {
                  final boolean resultPageFull =
                      error == null && availableInstances.size() >= AVAILABILITY_CHECK_BATCH_SIZE;
                  if (error == null) {
                    LOG.trace("Available process instances items: {}", availableInstances.size());
                    processAvailableInstances(availableInstances);
                  } else {
                    LOG.warn("Error while checking for available process instances", error);
                  }
                  if (resultPageFull) {
                    fullPageCounter.increment();
                  }
                  checkAgainImmediately = resultPageFull;
                } catch (final Exception e) {
                  LOG.error("Failed to process availability check response. Will retry...", e);
                }

                try {
                  cleanUpStaleInstances();
                } catch (final Exception e) {
                  LOG.error("Failed to clean up stale instances. Will retry...", e);
                }
              } finally {
                if (checkAgainImmediately) {
                  // the whole batch was available, so more are likely available beyond it: don't
                  // wait for the interval. Otherwise (errors, processing failures, data not yet
                  // searchable, not a full page) keep the interval to not hammer a struggling
                  // backend.
                  scheduleCheck(0);
                } else {
                  rescheduleCheck(duration);
                }
              }
            },
            piCheckExecutorService);
  }

  /** A checker that throws or returns null takes the same path as a failed check. */
  private CompletionStage<List<Long>> findAvailableInstances(final List<Long> keys) {
    try {
      return Objects.requireNonNull(
          availabilityChecker.findAvailableInstances(keys), "availability check returned null");
    } catch (final Exception e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private void cleanUpStaleInstances() {
    // clean up stale instances which exceeded the max duration - to save memory
    final var stale = pendingInstances.removeOlderThan(clock.getNanos(), MAX_DURATION);
    // Still record the latency so a plateau at the limit stays visible, and count the timeout
    // separately so it is not mistaken for an instance found at the limit.
    stale.forEach(this::recordTimedOut);
    recordRemoved(stale, "removed as stale, not retrieved");
  }

  private void processAvailableInstances(final List<Long> availableInstances) {
    recordRemoved(pendingInstances.removeAvailable(availableInstances), "retrieved");
  }

  private void recordTimedOut(final PendingInstance awaitingPI) {
    timedOutCounter(Protocol.decodePartitionId(awaitingPI.processInstanceKey())).increment();
  }

  private Counter timedOutCounter(final int partitionId) {
    return partitionToTimedOutCounterMap.computeIfAbsent(
        partitionId,
        key ->
            Counter.builder(StarterLatencyMetricsDoc.DATA_AVAILABILITY_TIMED_OUT.getName())
                .description(StarterLatencyMetricsDoc.DATA_AVAILABILITY_TIMED_OUT.getDescription())
                .tag(StarterMetricKeyNames.PARTITION.asString(), Integer.toString(key))
                .register(registry));
  }

  private void recordRemoved(final List<PendingInstance> removed, final String outcome) {
    final long now = clock.getNanos();
    for (final var instance : removed) {
      final long durationNanos = now - instance.startTimeNanos();
      LOG.trace(
          "Process instance {} {} after {} ms",
          instance.processInstanceKey(),
          outcome,
          TimeUnit.NANOSECONDS.toMillis(durationNanos));
      recordInstanceAvailable(instance, durationNanos);
    }
  }

  private void recordInstanceAvailable(final PendingInstance awaitingPI, final long durationNanos) {
    final int partitionId = Protocol.decodePartitionId(awaitingPI.processInstanceKey());
    partitionToTimerMap
        .computeIfAbsent(
            partitionId,
            key ->
                MicrometerUtil.buildTimer(StarterLatencyMetricsDoc.DATA_AVAILABILITY_LATENCY)
                    .tag(StarterMetricKeyNames.PARTITION.asString(), Integer.toString(key))
                    .register(registry))
        .record(durationNanos, TimeUnit.NANOSECONDS);
  }

  /** Tracks the availability of the started instance, if the sampler selects it. */
  public void recordProcessInstanceStart(final long processInstanceKey, final long startTimeNanos) {
    if (pendingInstances.recordStart(processInstanceKey, startTimeNanos)) {
      // Register the timeout counter at zero as soon as the partition is tracked: Prometheus can
      // only see a first timeout as an increase if the series already exists.
      timedOutCounter(Protocol.decodePartitionId(processInstanceKey));
    }
  }

  /**
   * Interface to check the availability of process instances.
   *
   * <p>Used to decouple the availability checking logic from the ProcessInstanceStartMeter.
   */
  public interface AvailabilityChecker {
    /**
     * Finds the process instances that are available from the given list of process instance keys.
     *
     * @param processInstanceKeys the list of process instance keys to check
     * @return a CompletionStage that, when completed, provides the list of available process
     *     instance keys; a {@code null} return counts as a failed check
     */
    @Nullable CompletionStage<List<Long>> findAvailableInstances(List<Long> processInstanceKeys);
  }
}
