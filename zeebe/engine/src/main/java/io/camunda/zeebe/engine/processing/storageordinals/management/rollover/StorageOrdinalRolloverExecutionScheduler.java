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
import io.camunda.zeebe.engine.state.storageordinal.PersistedStorageOrdinal;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.SimpleProcessingScheduleService.ScheduledTask;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.time.InstantSource;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;

/**
 * On partition 1, when archiverless is enabled, appends {@code ROLLOVER} commands. First, it rolls
 * over each active storage ordinal that its strategy reports as due. Then it issues a first storage
 * ordinal for each strategy that has no active one. If the scope of that strategy has an active
 * storage ordinal that no strategy manages, the first storage ordinal replaces it. Last, it appends
 * a {@code CLOSE} command for each other active storage ordinal that no strategy manages. It
 * reschedules itself after each run, at the earliest time at which a storage ordinal is due.
 *
 * <p>When archiverless is disabled it schedules nothing, also if the state holds storage ordinals.
 * While the stream processor is paused, a run does not schedule the next one. A resume starts a new
 * run and cancels the one that is still scheduled, so that only one chain of runs exists.
 */
public class StorageOrdinalRolloverExecutionScheduler implements StreamProcessorLifecycleAware {
  private static final Duration DEFAULT_ORDINAL_ROLLOVER_DURATION =
      Duration.ofMillis(10_000); //  Duration.ofHours(3);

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

  private void schedule(final long next) {
    if (!shouldReschedule) {
      return;
    }
    final ScheduledTask nextTask =
        processingContext.getScheduleService().runAtAsync(next, this::rollover);
    ofNullable(scheduledTask.getAndSet(nextTask)).ifPresent(ScheduledTask::cancel);
  }

  private TaskResult rollover(final TaskResultBuilder taskResultBuilder) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();
    try {
      nextRolloverDue = executeRollover(taskResultBuilder);
      return taskResultBuilder.build();
    } finally {
      schedule(nextRolloverDue);
    }
  }

  private long executeRollover(final TaskResultBuilder taskResultBuilder) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();
    final Map<String, Integer> activeOrdinalForStrategy = new HashMap<>();
    // in the order of the state, so that the order of the close commands is the same in each run
    final Map<String, StorageOrdinalRecord> pendingCloseOrdinalsByScope = new LinkedHashMap<>();

    // step 1: roll over the active ordinals that are due
    final List<PersistedStorageOrdinal> activeOrdinals = managementBehaviours.getActiveOrdinals();
    for (final PersistedStorageOrdinal activeOrdinal : activeOrdinals) {
      final StorageOrdinalRecord activeOrdinalRecord = managementBehaviours.wrap(activeOrdinal);

      final Optional<StorageOrdinalRolloverStrategy> maybeRolloverStrategy =
          managementBehaviours.maybeGetRolloverUsingStrategy(activeOrdinalRecord);

      if (maybeRolloverStrategy.isPresent()) {
        final StorageOrdinalRolloverStrategy rolloverStrategy = maybeRolloverStrategy.get();

        if (rolloverStrategy.shouldRollover(activeOrdinalRecord)) {
          final StorageOrdinalRecord rolledStorageOrdinal =
              appendRolloverOrdinalCommand(
                  taskResultBuilder, rolloverStrategy, activeOrdinalRecord);

          nextRolloverDue =
              getEarliestRolloverDueAt(nextRolloverDue, rolloverStrategy, rolledStorageOrdinal);

          activeOrdinalForStrategy.put(
              rolloverStrategy.getShortCode(), rolledStorageOrdinal.getStorageOrdinal());
        } else {
          nextRolloverDue =
              getEarliestRolloverDueAt(nextRolloverDue, rolloverStrategy, activeOrdinalRecord);

          activeOrdinalForStrategy.put(
              rolloverStrategy.getShortCode(), activeOrdinalRecord.getStorageOrdinal());
        }
      } else {
        // no rollover strategy manages this ordinal. Step 2 replaces it if a strategy issues its
        // first ordinal for the same scope, if not, step 3 closes it
        pendingCloseOrdinalsByScope.put(
            activeOrdinalRecord.getIssuedByStrategyScope(), activeOrdinalRecord);
      }
    }

    // step 2: issue a first ordinal for each strategy that has no active ordinal. If the scope of
    // the strategy has an active ordinal that no strategy manages, this first ordinal replaces it,
    // so that the processor closes the old one and activates the new one in one step, and the new
    // one names the one that it replaced
    final List<StorageOrdinalRolloverStrategy> rolloverStrategies =
        managementBehaviours.getRolloverStrategies();
    for (final StorageOrdinalRolloverStrategy rolloverStrategy : rolloverStrategies) {
      if (!activeOrdinalForStrategy.containsKey(rolloverStrategy.getShortCode())) {
        // null when the scope has no active ordinal, then the first ordinal replaces none
        final StorageOrdinalRecord replacedStorageOrdinal =
            pendingCloseOrdinalsByScope.remove(rolloverStrategy.getScopeId());

        final StorageOrdinalRecord rolledStorageOrdinal =
            appendRolloverOrdinalCommand(
                taskResultBuilder, rolloverStrategy, replacedStorageOrdinal);

        nextRolloverDue =
            getEarliestRolloverDueAt(nextRolloverDue, rolloverStrategy, rolledStorageOrdinal);

        activeOrdinalForStrategy.put(
            rolloverStrategy.getShortCode(), rolledStorageOrdinal.getStorageOrdinal());
      }
    }

    // step 3: close the active ordinals that no strategy manages and that step 2 did not replace
    for (final StorageOrdinalRecord pendingCloseOrdinal : pendingCloseOrdinalsByScope.values()) {
      LOGGER.info(
          "No rollover strategy found for active ordinal: {}, trigger closing ordinal.",
          pendingCloseOrdinal);
      taskResultBuilder.appendCommandRecord(
          StorageOrdinalManagementIntent.CLOSE,
          managementBehaviours.closeOrdinal(pendingCloseOrdinal, null));
    }

    return nextRolloverDue;
  }

  private StorageOrdinalRecord appendRolloverOrdinalCommand(
      final TaskResultBuilder taskResultBuilder,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalRecord currentActiveOrdinalRecord) {

    // with no current ordinal this is the first storage ordinal of the scope, so it replaces none
    final int replacesOrdinal =
        currentActiveOrdinalRecord != null
            ? currentActiveOrdinalRecord.getStorageOrdinal()
            : StorageOrdinalUtils.NO_STORAGE_ORDINAL;

    final int nextOrdinal = strategy.getNextStorageOrdinal(currentActiveOrdinalRecord);

    // the ordinal can be in the state already, for example when a fixed pool issues it again. Then
    // it is made active again, so that its stored values are kept and not replaced by new ones
    final Optional<PersistedStorageOrdinal> maybeExistingOrdinal =
        managementBehaviours.maybeGetStorageOrdinalRecord(nextOrdinal);

    final StorageOrdinalRecord nextOrdinalRecord;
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

  private long getDefaultNextRolloverDueAt() {
    return clock.millis() + DEFAULT_ORDINAL_ROLLOVER_DURATION.toMillis();
  }

  private static long getEarliestRolloverDueAt(
      final long currentEarliest,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalRecord storageOrdinal) {
    final long nextRolloverDue = strategy.getNextRolloverDue(storageOrdinal);
    return Math.min(currentEarliest, nextRolloverDue);
  }
}
