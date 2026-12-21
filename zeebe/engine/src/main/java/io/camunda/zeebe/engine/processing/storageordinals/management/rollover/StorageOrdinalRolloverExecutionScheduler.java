/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static java.util.Optional.ofNullable;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.Loggers;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils;
import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.state.storageordinal.PersistedManagementStorageOrdinal;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.SimpleProcessingScheduleService.ScheduledTask;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;

/**
 * On partition 1, when archiverless is enabled, appends {@code ROLLOVER} commands. First, it rolls
 * over each active storage ordinal that its strategy reports as due. Then it issues a new storage
 * ordinal from each strategy that has no active one. If the scope of that strategy has an active
 * storage ordinal that no strategy manages, the new storage ordinal replaces it. Last, it appends a
 * {@code CLOSE} command for each other active storage ordinal that no strategy manages. It
 * reschedules itself after each run, at the earliest time at which a storage ordinal is due, but
 * not earlier than {@link #MIN_ORDINAL_ROLLOVER_DURATION} after the run.
 *
 * <p>When archiverless is disabled it schedules nothing, also if the state holds storage ordinals.
 * While the stream processor is paused, a run does not schedule the next one. A resume starts a new
 * run and cancels the one that is still scheduled, so that only one chain of runs exists.
 */
public class StorageOrdinalRolloverExecutionScheduler implements StreamProcessorLifecycleAware {

  /**
   * The shortest time between two runs. Without this limit, a strategy that reports a due time in
   * the past for a storage ordinal that it does not roll over makes each run schedule the next one
   * at once, and the runs do not stop.
   */
  static final Duration MIN_ORDINAL_ROLLOVER_DURATION = Duration.ofMinutes(5);

  /** The longest time between two runs, used when no storage ordinal is due before it. */
  static final Duration DEFAULT_ORDINAL_ROLLOVER_DURATION = Duration.ofHours(3);

  private static final Logger LOGGER = Loggers.ENGINE_PROCESSING_LOGGER;

  private final StorageOrdinalManagementBehaviours managementBehaviours;
  private final EngineConfiguration config;
  private final InstantSource clock;

  private ReadonlyStreamProcessorContext processingContext;

  /** False while the stream processor is paused, closed or failed, so that a run ends its chain. */
  private volatile boolean shouldReschedule = false;

  /** The next run, kept so that a new schedule can cancel it and only one chain of runs exists. */
  private final AtomicReference<ScheduledTask> scheduledTask = new AtomicReference<>();

  public StorageOrdinalRolloverExecutionScheduler(
      final StorageOrdinalManagementBehaviours managementBehaviours,
      final EngineConfiguration config,
      final InstantSource clock) {
    this.managementBehaviours = managementBehaviours;
    this.clock = clock;
    this.config = config;
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    if (!config.isArchiverlessEnabled()
        || context.getPartitionId() != Protocol.DEPLOYMENT_PARTITION) {
      return;
    }
    processingContext = context;
    shouldReschedule = true;
    schedule(0L);
  }

  @Override
  public void onClose() {
    shouldReschedule = false;
  }

  @Override
  public void onFailed() {
    shouldReschedule = false;
  }

  @Override
  public void onPaused() {
    shouldReschedule = false;
  }

  @Override
  public void onResumed() {
    if (processingContext == null) {
      // archiverless is disabled, or this partition does not manage the storage ordinals
      return;
    }
    shouldReschedule = true;
    schedule(0L);
  }

  /**
   * Schedules the next run and cancels the run that was scheduled before, so that only one chain of
   * runs exists. It schedules nothing while the stream processor is paused, closed or failed.
   *
   * <p>The method is synchronized, because a run on the asynchronous actor can end before the
   * thread that scheduled it has stored its handle. Without the lock, that thread then replaces the
   * handle of the next run and cancels the next run, and the chain of runs ends.
   *
   * @param next the time of the next run in epoch milliseconds, a time in the past runs at once
   */
  private synchronized void schedule(final long next) {
    if (!shouldReschedule) {
      return;
    }
    final ScheduledTask nextTask =
        processingContext.getScheduleService().runAtAsync(next, this::rollover);
    ofNullable(scheduledTask.getAndSet(nextTask)).ifPresent(ScheduledTask::cancel);
  }

  /**
   * The scheduled task. It does one run and then schedules the next one. It schedules the next one
   * also when the run fails, after the default interval, so that an error does not end the chain of
   * runs.
   *
   * @return the commands of this run
   */
  private TaskResult rollover(final TaskResultBuilder taskResultBuilder) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();
    try {
      nextRolloverDue = executeRollover(taskResultBuilder);
      return taskResultBuilder.build();
    } finally {
      schedule(nextRolloverDue);
    }
  }

  /**
   * Appends the commands of one run in three steps:
   *
   * <ol>
   *   <li>Rolls over each active storage ordinal that its strategy reports as due.
   *   <li>Issues a new storage ordinal from each strategy that has no active one.
   *   <li>Closes each active storage ordinal that no strategy manages.
   * </ol>
   *
   * <p>Two collections carry the results from one step to the next:
   *
   * <ul>
   *   <li>The strategies that have an active storage ordinal. Step 1 collects them, and step 2
   *       issues a new storage ordinal only from the other strategies.
   *   <li>The active storage ordinals that no strategy manages. Step 1 collects them, step 2
   *       removes each one that a new storage ordinal replaces, and step 3 closes the remainder.
   * </ul>
   *
   * @return the time at which the next run is due, in epoch milliseconds
   */
  private long executeRollover(final TaskResultBuilder taskResultBuilder) {
    final Set<String> strategiesWithActiveOrdinal = new HashSet<>();
    // in the order of the state, so that the order of the close commands is the same in each run
    final Map<String, StorageOrdinalManagementRecord> pendingCloseOrdinalsByScope =
        new LinkedHashMap<>();

    final long earliestDueOfActiveOrdinals =
        rolloverAllDueActiveStorageOrdinals(
            taskResultBuilder, strategiesWithActiveOrdinal, pendingCloseOrdinalsByScope);

    final long earliestDueOfNewOrdinals =
        issueStorageOrdinalForStrategiesWithoutActiveOrdinal(
            taskResultBuilder, strategiesWithActiveOrdinal, pendingCloseOrdinalsByScope);

    closeActiveStorageOrdinalsWithoutStrategy(
        taskResultBuilder, pendingCloseOrdinalsByScope.values());

    return getNextRolloverDueTime(earliestDueOfActiveOrdinals, earliestDueOfNewOrdinals);
  }

  /**
   * Step 1: looks at each active storage ordinal. If a strategy manages it and reports it as due,
   * this step appends a {@code ROLLOVER} command for the next storage ordinal of that strategy.
   *
   * @param strategiesWithActiveOrdinal receives the short code of each strategy that manages an
   *     active storage ordinal, so that step 2 does not issue a new one from it
   * @param pendingCloseOrdinalsByScope receives, by scope, each active storage ordinal that no
   *     strategy manages, for step 2 to replace or step 3 to close
   * @return the earliest time at which a storage ordinal that a strategy manages is due, and not
   *     later than the default interval from now
   */
  private long rolloverAllDueActiveStorageOrdinals(
      final TaskResultBuilder taskResultBuilder,
      final Set<String> strategiesWithActiveOrdinal,
      final Map<String, StorageOrdinalManagementRecord> pendingCloseOrdinalsByScope) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();

    for (final PersistedManagementStorageOrdinal activeOrdinal :
        managementBehaviours.getActiveOrdinals()) {
      final StorageOrdinalManagementRecord activeOrdinalRecord =
          managementBehaviours.wrap(activeOrdinal);

      final Optional<StorageOrdinalRolloverStrategy> maybeRolloverStrategy =
          managementBehaviours.maybeGetRolloverUsingStrategy(activeOrdinalRecord);

      if (maybeRolloverStrategy.isPresent()) {
        final StorageOrdinalRolloverStrategy rolloverStrategy = maybeRolloverStrategy.get();

        // the storage ordinal that is active for the strategy after this run
        final StorageOrdinalManagementRecord currentOrdinalRecord =
            rolloverStrategy.shouldRollover(activeOrdinalRecord)
                ? appendRolloverOrdinalCommand(
                    taskResultBuilder, rolloverStrategy, activeOrdinalRecord)
                : activeOrdinalRecord;

        nextRolloverDue =
            getEarliestRolloverDueAt(nextRolloverDue, rolloverStrategy, currentOrdinalRecord);

        strategiesWithActiveOrdinal.add(rolloverStrategy.getShortCode());
      } else {
        pendingCloseOrdinalsByScope.put(
            activeOrdinalRecord.getIssuedByStrategyScope(), activeOrdinalRecord);
      }
    }

    return nextRolloverDue;
  }

  /**
   * Step 2: appends a {@code ROLLOVER} command for a new storage ordinal from each strategy that
   * has no active one. If the scope of the strategy has an active storage ordinal that no strategy
   * manages, the new storage ordinal replaces it. Then the processor closes the old one and
   * activates the new one in one step, and the new one names the one that it replaced.
   *
   * @param strategiesWithActiveOrdinal the strategies that step 1 found an active storage ordinal
   *     for. This step adds each strategy that it issues a new storage ordinal from
   * @param pendingCloseOrdinalsByScope the active storage ordinals that no strategy manages. This
   *     step removes each one that a new storage ordinal replaces, so that step 3 does not close it
   * @return the earliest time at which a new storage ordinal of this step is due, and not later
   *     than the default interval from now
   */
  private long issueStorageOrdinalForStrategiesWithoutActiveOrdinal(
      final TaskResultBuilder taskResultBuilder,
      final Set<String> strategiesWithActiveOrdinal,
      final Map<String, StorageOrdinalManagementRecord> pendingCloseOrdinalsByScope) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();

    for (final StorageOrdinalRolloverStrategy rolloverStrategy :
        managementBehaviours.getRolloverStrategies()) {
      if (!strategiesWithActiveOrdinal.contains(rolloverStrategy.getShortCode())) {
        // null when the scope has no active ordinal, then the new ordinal replaces none
        final StorageOrdinalManagementRecord replacedStorageOrdinal =
            pendingCloseOrdinalsByScope.remove(rolloverStrategy.getScopeId());

        final StorageOrdinalManagementRecord newStorageOrdinal =
            appendRolloverOrdinalCommand(
                taskResultBuilder, rolloverStrategy, replacedStorageOrdinal);

        nextRolloverDue =
            getEarliestRolloverDueAt(nextRolloverDue, rolloverStrategy, newStorageOrdinal);

        strategiesWithActiveOrdinal.add(rolloverStrategy.getShortCode());
      }
    }

    return nextRolloverDue;
  }

  /**
   * Step 3: appends a {@code CLOSE} command for each active storage ordinal that no strategy
   * manages and that step 2 did not replace.
   */
  private void closeActiveStorageOrdinalsWithoutStrategy(
      final TaskResultBuilder taskResultBuilder,
      final Collection<StorageOrdinalManagementRecord> pendingCloseOrdinals) {
    for (final StorageOrdinalManagementRecord pendingCloseOrdinal : pendingCloseOrdinals) {
      LOGGER.info(
          "No rollover strategy found for active ordinal: {}, trigger closing ordinal.",
          pendingCloseOrdinal);
      taskResultBuilder.appendCommandRecord(
          StorageOrdinalManagementIntent.CLOSE,
          managementBehaviours.closeOrdinal(pendingCloseOrdinal, null));
    }
  }

  /**
   * Appends a {@code ROLLOVER} command for the next storage ordinal of the strategy. If the state
   * has that storage ordinal already, for example when a fixed pool issues it again, it is made
   * active again, so that its stored values are kept. If not, a new record is made.
   *
   * @param currentActiveOrdinalRecord the active storage ordinal that the next one replaces, or
   *     null when the scope has none, then the next one replaces none
   * @return the record of the command, which is the storage ordinal that becomes active
   */
  private StorageOrdinalManagementRecord appendRolloverOrdinalCommand(
      final TaskResultBuilder taskResultBuilder,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalManagementRecord currentActiveOrdinalRecord) {

    final int replacesOrdinal =
        currentActiveOrdinalRecord != null
            ? currentActiveOrdinalRecord.getStorageOrdinal()
            : StorageOrdinalUtils.NO_STORAGE_ORDINAL;

    final int nextOrdinal = strategy.getNextStorageOrdinal(currentActiveOrdinalRecord);

    final Optional<PersistedManagementStorageOrdinal> maybeExistingOrdinal =
        managementBehaviours.maybeGetStorageOrdinalRecord(nextOrdinal);

    final StorageOrdinalManagementRecord nextOrdinalRecord;
    if (maybeExistingOrdinal.isPresent()) {
      nextOrdinalRecord =
          managementBehaviours.reactivateOrdinal(
              managementBehaviours.wrap(maybeExistingOrdinal.get()), strategy, replacesOrdinal);
    } else {
      nextOrdinalRecord =
          managementBehaviours.createStorageOrdinal(strategy, nextOrdinal, replacesOrdinal);
    }

    LOGGER.info(
        "Rolling over {} ordinal with {} strategy, new replacement ordinal is {}",
        currentActiveOrdinalRecord,
        strategy.getShortCode(),
        nextOrdinal);

    taskResultBuilder.appendCommandRecord(
        StorageOrdinalManagementIntent.ROLLOVER, nextOrdinalRecord);

    return nextOrdinalRecord;
  }

  /**
   * Returns the time of the next run when no storage ordinal is due before it, which is the default
   * interval from now. This is the upper limit for the time between two runs.
   */
  private long getDefaultNextRolloverDueAt() {
    return clock.millis() + DEFAULT_ORDINAL_ROLLOVER_DURATION.toMillis();
  }

  /**
   * Returns the earlier of two times: the given time, and the time at which the strategy reports
   * the storage ordinal as due.
   */
  private static long getEarliestRolloverDueAt(
      final long currentEarliest,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalManagementRecord storageOrdinal) {
    final long nextRolloverDue = strategy.getNextRolloverDue(storageOrdinal);
    return Math.min(currentEarliest, nextRolloverDue);
  }

  /**
   * Returns the time of the next run. It is the earlier of the two due times, but not earlier than
   * {@link #MIN_ORDINAL_ROLLOVER_DURATION} from now. Thus a due time in the past, or a due time
   * that is very near, cannot make the scheduler run in a fast loop.
   */
  private long getNextRolloverDueTime(
      final long earliestDueOfActiveOrdinals, final long earliestDueOfNewOrdinals) {
    final long earliestDue = Math.min(earliestDueOfActiveOrdinals, earliestDueOfNewOrdinals);
    final long earliestAllowed = clock.millis() + MIN_ORDINAL_ROLLOVER_DURATION.toMillis();
    return Math.max(earliestDue, earliestAllowed);
  }
}
