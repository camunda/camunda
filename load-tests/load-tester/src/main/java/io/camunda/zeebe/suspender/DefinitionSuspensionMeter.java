/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.suspender;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ResumeProcessDefinitionVersionResult;
import io.camunda.client.api.response.SuspendProcessDefinitionVersionResult;
import io.camunda.client.api.search.enums.BatchOperationState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.BatchOperation;
import io.camunda.zeebe.config.DefinitionSuspenderProperties;
import io.camunda.zeebe.config.DefinitionSuspenderProperties.SuspendMode;
import io.camunda.zeebe.config.DefinitionSuspenderProperties.Target;
import io.camunda.zeebe.config.LoadTesterProperties;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.starter.StarterFinished;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
 * Suspends and resumes the instances of a process, either by suspending the definition with its
 * instances or with a process instance batch operation, while the starter's workload keeps running,
 * to measure how long the batch operations take and how much they slow down the unrelated workload.
 * Running both on the same load compares definition suspension against instance suspension.
 *
 * <p>The target is either the starter's own process ({@code target: STARTER}) or a process the
 * meter deploys in {@code version-count} versions and creates {@code instance-count} instances of,
 * spread over the versions ({@code target: OWN}). Each cycle:
 *
 * <ol>
 *   <li>for an own target, creates the instances still missing at {@code fill-rate} and waits until
 *       secondary storage shows the newest instance of every partition, because the batch operation
 *       reads its items from there,
 *   <li>waits until {@code quiet-before-suspend} has passed since the planned end of the creation,
 *       so its load doesn't overlap the suspend,
 *   <li>suspends and waits for the batch operation to finish,
 *   <li>holds, then resumes the same way, then settles,
 *   <li>with {@code recreate-each-cycle}, cancels the instances it created.
 * </ol>
 *
 * <p>An own target's instances fan out into {@code job-count} jobs, {@code subscription-count}
 * message subscriptions, {@code user-task-count} user tasks and {@code timer-count} timers each, as
 * far as its model uses them. The timers of {@code buffered-timer-count} instances come due during
 * the hold, so their triggers are buffered and drained on resume; all other timers never come due
 * during the test. With {@code suspend-enabled} off, the cycle runs the same way without suspending
 * anything: the baseline arm.
 */
@Component
@Profile("starter")
@ConditionalOnProperty(name = "load-tester.definition-suspender.enabled", havingValue = "true")
public class DefinitionSuspensionMeter implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(DefinitionSuspensionMeter.class);
  private static final Logger THROTTLED_LOGGER = new ThrottledLogger(LOG, Duration.ofSeconds(5));
  private static final String NEVER_DUE = "2099-01-01T00:00:00Z";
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
  private final Map<String, AtomicLong> gauges = new ConcurrentHashMap<>();
  private final AtomicInteger cycles = new AtomicInteger();
  private volatile List<Long> versionKeys = List.of();
  private volatile StartEventProbe startEventProbe;
  private DeploymentProbe deploymentProbe;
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
    if (cfg.getTarget() == Target.STARTER) {
      cfg.setProcessId(properties.getStarter().getProcessId());
    }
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
        "Starting definition suspension meter: target={} '{}', suspendMode={}, "
            + "versions={} at {}/s, instances={}, fillRate={}/s, suspendEnabled={}, "
            + "includeProcessInstances={}, quietBeforeSuspend={}, hold={}, settle={}, "
            + "bufferedTimers={} at +{} over {}",
        cfg.getTarget(),
        cfg.getProcessId(),
        cfg.getSuspendMode(),
        cfg.getVersionCount(),
        cfg.getDeployRate(),
        cfg.getInstanceCount(),
        cfg.getFillRate(),
        cfg.isSuspendEnabled(),
        cfg.isIncludeProcessInstances(),
        cfg.getQuietBeforeSuspend(),
        cfg.getHoldDuration(),
        cfg.getSettle(),
        cfg.getBufferedTimerCount(),
        cfg.getBufferedTimerOffset(),
        cfg.getBufferedTimerSpread());
    // deploying many versions takes a while, so it runs on the executor, ahead of the first cycle
    if (cfg.getTarget() == Target.OWN) {
      executor.execute(this::deployVersions);
    }
    if (cfg.getSuspendMode() == SuspendMode.DEFINITION) {
      executor.execute(this::resumeLeftoverSuspension);
    }
    executor.scheduleWithFixedDelay(this::cycle, 0, 1, TimeUnit.MILLISECONDS);
    if (cfg.getDeployProbeInterval().isPositive()) {
      deploymentProbe =
          new DeploymentProbe(
              registry,
              queryClient,
              cfg.getDeployProbeInterval(),
              cfg.getDeployProbeTimeout(),
              () -> Phase.values()[phase.get()].name().toLowerCase(Locale.ROOT));
      deploymentProbe.start();
    }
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

  /**
   * The model of the given version: the target process with the version number as its name, so the
   * engine sees a changed resource and creates a new version.
   */
  static String versionModel(final String model, final String processId, final int version) {
    final String processStart = "<bpmn:process id=\"" + processId + "\"";
    if (!model.contains(processStart)) {
      throw new IllegalArgumentException("Expected the model to define process " + processId);
    }
    return model.replace(processStart, processStart + " name=\"v" + version + "\"");
  }

  private void registerMetrics() {
    Gauge.builder("definition_suspender_phase", phase, AtomicInteger::get)
        .description(
            "Current cycle phase: 0 idle, 1 deploying, 2 filling, 3 waiting before suspend, "
                + "4 suspending, 5 holding, 6 resuming, 7 settling, 8 canceling")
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

  private void deployVersions() {
    phase.set(Phase.DEPLOYING.ordinal());
    try {
      versionKeys = deployVersionsAtRate();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    LOG.info("Deployed {} versions of '{}'", versionKeys.size(), cfg.getProcessId());
    if (cfg.getStartEventRate() > 0) {
      startEventProbe =
          new StartEventProbe(
              registry, client, cfg.getStartEventRate(), cfg.getStartMessageTtl(), versionKeys);
      startEventProbe.start();
    }
    phase.set(Phase.IDLE.ordinal());
  }

  /**
   * Deploys the versions one by one at {@code deploy-rate}: each deployment is distributed to every
   * partition, so thousands of them at once would load the cluster like a burst of creations.
   */
  private List<Long> deployVersionsAtRate() throws InterruptedException {
    final String model = readModel();
    final long nanosPerDeployment = TimeUnit.SECONDS.toNanos(1) / Math.max(1, cfg.getDeployRate());
    final List<Long> keys = new ArrayList<>(cfg.getVersionCount());
    long next = System.nanoTime();
    for (int version = 1; version <= cfg.getVersionCount(); version++) {
      final long wait = next - System.nanoTime();
      if (wait > 0) {
        TimeUnit.NANOSECONDS.sleep(wait);
      }
      next += nanosPerDeployment;
      // deploying an unchanged resource again returns the existing version, so a restarted
      // starter finds the same versions
      final var deployment =
          client
              .newDeployResourceCommand()
              .addResourceStringUtf8(
                  versionModel(model, cfg.getProcessId(), version), cfg.getProcessId() + ".bpmn")
              .send()
              .join();
      keys.add(deployment.getProcesses().getFirst().getProcessDefinitionKey());
      if (version % 500 == 0) {
        LOG.info("Deployed {} of {} versions", version, cfg.getVersionCount());
      }
    }
    return List.copyOf(keys);
  }

  private String readModel() {
    try (final InputStream in =
        getClass().getClassLoader().getResourceAsStream(cfg.getBpmnPath())) {
      if (in == null) {
        throw new IllegalStateException("No model at " + cfg.getBpmnPath());
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * A run that stopped between suspend and resume leaves the definition suspended, and then every
   * creation of the next run is rejected.
   */
  private void resumeLeftoverSuspension() {
    try {
      queryClient
          .newResumeProcessDefinitionCommand()
          .processDefinitionId(cfg.getProcessId())
          .includeProcessInstances(cfg.isIncludeProcessInstances())
          .send()
          .join();
    } catch (final Exception e) {
      LOG.warn("Could not resume leftover suspension of '{}'", cfg.getProcessId(), e);
    }
  }

  private void cycle() {
    try {
      runCycle(cycles.getAndIncrement() == 0);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (final Exception e) {
      // an exception escaping to the executor cancels all further cycles
      LOG.warn("Definition suspend/resume cycle failed", e);
    } finally {
      phase.set(Phase.IDLE.ordinal());
    }
  }

  private void runCycle(final boolean first) throws InterruptedException {
    final int fillCount = fillCount(first);
    final Instant plannedSuspend =
        Instant.now().plus(cfg.fillDuration(fillCount)).plus(cfg.getQuietBeforeSuspend());

    List<Long> created = List.of();
    if (fillCount > 0) {
      phase.set(Phase.FILLING.ordinal());
      final FillResult fill =
          fill(fillCount, plannedSuspend.plus(cfg.getBufferedTimerOffset()), cycles.get());
      created = fill.created();
      phase.set(Phase.WAITING_BEFORE_SUSPEND.ordinal());
      awaitVisible(fill.newestPerPartition());
    }
    phase.set(Phase.WAITING_BEFORE_SUSPEND.ordinal());
    sleepUntil(plannedSuspend);

    final Instant suspendAt = Instant.now();
    final Duration delay = Duration.between(plannedSuspend, suspendAt);
    suspendDelay.record(delay);
    if (delay.compareTo(Duration.ofSeconds(5)) > 0) {
      LOG.warn(
          "Suspending {} later than planned, the buffered timers don't move with it; "
              + "raise quiet-before-suspend",
          delay);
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
    if (cfg.isRecreateEachCycle()) {
      phase.set(Phase.CANCELING.ordinal());
      cancel(created);
    }
  }

  /**
   * The instances this cycle creates: none for the starter's process; all of them in the first
   * cycle or when they are recreated each cycle; otherwise only the ones whose buffered timers
   * completed them in the previous cycle.
   */
  private int fillCount(final boolean first) {
    if (cfg.getTarget() == Target.STARTER) {
      return 0;
    }
    return first || cfg.isRecreateEachCycle()
        ? cfg.getInstanceCount()
        : cfg.getBufferedTimerCount();
  }

  /** Cancels the given instances at the fill rate, so the cancellation load builds up gradually. */
  private void cancel(final List<Long> keys) throws InterruptedException {
    final long nanosPerInstance = TimeUnit.SECONDS.toNanos(1) / Math.max(1, cfg.getFillRate());
    long next = System.nanoTime();
    for (final long key : keys) {
      final long wait = next - System.nanoTime();
      if (wait > 0) {
        TimeUnit.NANOSECONDS.sleep(wait);
      }
      next += nanosPerInstance;
      try {
        client.newCancelInstanceCommand(key).send().join();
      } catch (final Exception e) {
        THROTTLED_LOGGER.warn("Failed to cancel target instance {}", key, e);
      }
    }
  }

  /**
   * The variables of one own-target instance: its timer due date, and the collections its model
   * fans out over. The subscription correlation keys start with {@code keyPrefix}, so they are
   * unique across instances.
   */
  static Map<String, Object> instanceVariables(
      final String timerDate,
      final int jobCount,
      final int subscriptionCount,
      final int userTaskCount,
      final int timerCount,
      final String keyPrefix) {
    final List<String> subs = new ArrayList<>(subscriptionCount);
    for (int i = 0; i < subscriptionCount; i++) {
      subs.add(keyPrefix + "-" + i);
    }
    return Map.of(
        "timerDate",
        timerDate,
        "jobs",
        range(jobCount),
        "subs",
        subs,
        "userTasks",
        range(userTaskCount),
        "timers",
        range(timerCount));
  }

  private static List<Integer> range(final int count) {
    final List<Integer> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      list.add(i);
    }
    return list;
  }

  /**
   * Creates {@code count} instances at the fill rate, round-robin over the versions, with at most
   * {@code fill-max-in-flight} requests open. The first {@code buffered-timer-count} instances get
   * a timer due from {@code firstBufferedDue} on, the others one that never comes due during the
   * test.
   */
  private FillResult fill(final int count, final Instant firstBufferedDue, final int cycle)
      throws InterruptedException {
    final int buffered = Math.min(count, cfg.getBufferedTimerCount());
    final long nanosPerInstance = TimeUnit.SECONDS.toNanos(1) / Math.max(1, cfg.getFillRate());
    final Semaphore inFlight = new Semaphore(cfg.getFillMaxInFlight());
    final Map<Integer, Long> newest = new ConcurrentHashMap<>();
    final List<Long> created = Collections.synchronizedList(new ArrayList<>());

    long next = System.nanoTime();
    for (int i = 0; i < count; i++) {
      final long wait = next - System.nanoTime();
      if (wait > 0) {
        TimeUnit.NANOSECONDS.sleep(wait);
      }
      next += nanosPerInstance;
      final String timerDate =
          i < buffered
              ? timerDate(firstBufferedDue, cfg.getBufferedTimerSpread(), i, buffered)
              : NEVER_DUE;
      final var variables =
          instanceVariables(
              timerDate,
              cfg.getJobCount(),
              cfg.getSubscriptionCount(),
              cfg.getUserTaskCount(),
              cfg.getTimerCount(),
              "c" + cycle + "-i" + i);
      inFlight.acquire();
      client
          .newCreateInstanceCommand()
          .processDefinitionKey(versionKeys.get(i % versionKeys.size()))
          .variables(variables)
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
                created.add(key);
                newest.merge(Protocol.decodePartitionId(key), key, Math::max);
              });
    }
    inFlight.acquire(cfg.getFillMaxInFlight());
    inFlight.release(cfg.getFillMaxInFlight());
    LOG.info("Created {} target instances; newest per partition: {}", created.size(), newest);
    return new FillResult(new HashSet<>(newest.values()), List.copyOf(created));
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
    if (cfg.getSuspendMode() == SuspendMode.INSTANCES) {
      runOperation(
          "suspend",
          () ->
              new OperationResult(
                  queryClient
                      .newCreateBatchOperationCommand()
                      .processInstanceSuspend()
                      .filter(
                          f ->
                              f.processDefinitionId(cfg.getProcessId())
                                  .state(ProcessInstanceState.ACTIVE))
                      .send()
                      .join()
                      .getBatchOperationKey(),
                  0));
      return;
    }
    runOperation(
        "suspend",
        () -> {
          final var command = queryClient.newSuspendProcessDefinitionCommand();
          final var target =
              cfg.isLatestVersionOnly()
                  ? command.processDefinitionKey(versionKeys.getLast())
                  : command.processDefinitionId(cfg.getProcessId());
          expectStartEventHolder("suspend", cfg.isLatestVersionOnly() ? previousVersionKey() : -1);
          final var response =
              target.includeProcessInstances(cfg.isIncludeProcessInstances()).send().join();
          final long changed =
              response.getProcessDefinitions().stream()
                  .filter(
                      v ->
                          v.getOutcome() == SuspendProcessDefinitionVersionResult.Outcome.SUSPENDED)
                  .count();
          return new OperationResult(response.getBatchOperationKey(), changed);
        });
  }

  private void resume() throws InterruptedException {
    if (cfg.getSuspendMode() == SuspendMode.INSTANCES) {
      runOperation(
          "resume",
          () ->
              new OperationResult(
                  queryClient
                      .newCreateBatchOperationCommand()
                      .processInstanceResume()
                      .filter(
                          f ->
                              f.processDefinitionId(cfg.getProcessId())
                                  .state(ProcessInstanceState.SUSPENDED))
                      .send()
                      .join()
                      .getBatchOperationKey(),
                  0));
      return;
    }
    runOperation(
        "resume",
        () -> {
          final var command = queryClient.newResumeProcessDefinitionCommand();
          final var target =
              cfg.isLatestVersionOnly()
                  ? command.processDefinitionKey(versionKeys.getLast())
                  : command.processDefinitionId(cfg.getProcessId());
          expectStartEventHolder("resume", versionKeys.isEmpty() ? -1 : versionKeys.getLast());
          final var response =
              target.includeProcessInstances(cfg.isIncludeProcessInstances()).send().join();
          final long changed =
              response.getProcessDefinitions().stream()
                  .filter(
                      v -> v.getOutcome() == ResumeProcessDefinitionVersionResult.Outcome.RESUMED)
                  .count();
          return new OperationResult(response.getBatchOperationKey(), changed);
        });
  }

  /**
   * The version below the latest, which takes over the start events while the latest is suspended.
   */
  private long previousVersionKey() {
    return versionKeys.size() < 2 ? -1 : versionKeys.get(versionKeys.size() - 2);
  }

  private void expectStartEventHolder(final String operation, final long holderKey) {
    final StartEventProbe probe = startEventProbe;
    if (probe != null) {
      probe.expectHolder(operation, holderKey);
    }
  }

  /**
   * Sends the suspend or resume command, records its latency and the versions it changed, and waits
   * for its batch operation, if any, to finish.
   */
  private void runOperation(final String operation, final Supplier<OperationResult> command)
      throws InterruptedException {
    final long startNanos = System.nanoTime();
    final OperationResult result;
    try {
      result = command.get();
    } catch (final Exception e) {
      Counter.builder("definition_suspender_errors_total")
          .description("Suspend or resume commands that failed or were rejected")
          .tag("op", operation)
          .register(registry)
          .increment();
      LOG.warn("Failed to {} '{}'", operation, cfg.getProcessId(), e);
      return;
    }
    timer("definition_suspender_command_duration", "Latency of the command", operation)
        .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    if (cfg.getSuspendMode() == SuspendMode.DEFINITION) {
      gauge(
              "definition_suspender_changed_versions",
              "Versions the last command changed",
              operation,
              null)
          .set(result.changedVersions());
    }
    if (result.batchOperationKey() != null) {
      awaitBatchOperation(operation, result.batchOperationKey(), startNanos);
    }
  }

  private void awaitBatchOperation(
      final String operation, final String batchOperationKey, final long startNanos)
      throws InterruptedException {
    final Instant deadline = Instant.now().plus(cfg.getBatchTimeout());
    while (Instant.now().isBefore(deadline)) {
      final BatchOperation batch = fetchBatchOperation(batchOperationKey);
      if (batch != null && FINISHED_STATES.contains(batch.getStatus()) && countsSettled(batch)) {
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

  /**
   * The finished state can be visible before the last items are counted, so the item counts would
   * be short.
   */
  private static boolean countsSettled(final BatchOperation batch) {
    final Integer total = batch.getOperationsTotalCount();
    final int completed = Objects.requireNonNullElse(batch.getOperationsCompletedCount(), 0);
    final int failed = Objects.requireNonNullElse(batch.getOperationsFailedCount(), 0);
    return total == null || completed + failed >= total;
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
    gauge(
            "definition_suspender_batch_items",
            "Items of the last finished batch operation",
            operation,
            outcome)
        .set(count == null ? 0 : count);
  }

  private AtomicLong gauge(
      final String name, final String description, final String operation, final String outcome) {
    return gauges.computeIfAbsent(
        name + "/" + operation + "/" + outcome,
        ignored -> {
          final var value = new AtomicLong();
          final var builder =
              Gauge.builder(name, value, AtomicLong::get)
                  .description(description)
                  .tag("op", operation);
          if (outcome != null) {
            builder.tag("outcome", outcome);
          }
          builder.register(registry);
          return value;
        });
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
    final StartEventProbe probe = startEventProbe;
    if (probe != null) {
      probe.close();
    }
    if (deploymentProbe != null) {
      deploymentProbe.close();
    }
  }

  /** Order matters: the phase gauge reports the ordinal. */
  enum Phase {
    IDLE,
    DEPLOYING,
    FILLING,
    WAITING_BEFORE_SUSPEND,
    SUSPENDING,
    HOLDING,
    RESUMING,
    SETTLING,
    CANCELING
  }

  private record OperationResult(String batchOperationKey, long changedVersions) {}

  private record FillResult(Set<Long> newestPerPartition, List<Long> created) {}
}
