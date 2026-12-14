/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.Loggers;
import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.state.storageordinal.PersistedStorageOrdinal;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.Task;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;

/**
 * On partition 1, when archiverless is enabled, appends {@code ROLLOVER_ORDINAL} commands. First,
 * it rolls over each active storage ordinal that its strategy reports as due. Then it issues a
 * first storage ordinal for each strategy that has no active one. Last, it appends a {@code
 * CLOSE_ORDINAL} command for each active storage ordinal that no strategy manages. It reschedules
 * itself after each run, at the earliest time at which a storage ordinal is due.
 */
public class StorageOrdinalRolloverExecutionScheduler implements StreamProcessorLifecycleAware {
  private static final Duration DEFAULT_ORDINAL_ROLLOVER_DURATION =
      Duration.ofMillis(10_000); //  Duration.ofHours(3);
  private static final Duration DEFAULT_CHECK_ENABLED_ROLLOVER_DURATION =
      Duration.ofMillis(1_000); // Duration.ofMillis(600_000);

  private static final Logger LOGGER = Loggers.ENGINE_PROCESSING_LOGGER;

  private final StorageOrdinalManagementBehaviours managementBehaviours;
  private final EngineConfiguration config;
  private final InstantSource clock;

  private ReadonlyStreamProcessorContext processingContext;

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
    processingContext = context;
    schedule(0L, this::shouldEnableOrdinalRollover);
  }

  @Override
  public void onResumed() {
    schedule(0L, this::shouldEnableOrdinalRollover);
  }

  private void schedule(final long next, final Task scheduledTask) {
    processingContext.getScheduleService().runAtAsync(next, scheduledTask);
  }

  private TaskResult shouldEnableOrdinalRollover(final TaskResultBuilder taskResultBuilder) {
    if (!config.isArchiverlessEnabled()
        || processingContext.getPartitionId() != Protocol.DEPLOYMENT_PARTITION) {
      schedule(getDefaultNextCheckEnabledRolloverDueAt(), this::shouldEnableOrdinalRollover);
    } else {
      schedule(getDefaultNextRolloverDueAt(), this::rollover);
    }
    return taskResultBuilder.build();
  }

  private TaskResult rollover(final TaskResultBuilder taskResultBuilder) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();
    try {
      nextRolloverDue = executeRollover(taskResultBuilder);
      return taskResultBuilder.build();
    } finally {
      schedule(nextRolloverDue, this::rollover);
    }
  }

  private long executeRollover(final TaskResultBuilder taskResultBuilder) {
    long nextRolloverDue = getDefaultNextRolloverDueAt();
    final Map<String, Integer> activeOrdinalForStrategy = new HashMap<>();
    final List<StorageOrdinalRecord> pendingCloseOrdinals = new ArrayList<>();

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
        // no rollover strategy manages this ordinal, so it is closed after the rollover steps
        pendingCloseOrdinals.add(activeOrdinalRecord);
      }
    }

    // step 2: issue a first ordinal for each strategy that has no active ordinal
    final List<StorageOrdinalRolloverStrategy> rolloverStrategies =
        managementBehaviours.getRolloverStrategies();
    for (final StorageOrdinalRolloverStrategy rolloverStrategy : rolloverStrategies) {
      if (!activeOrdinalForStrategy.containsKey(rolloverStrategy.getShortCode())) {
        final StorageOrdinalRecord rolledStorageOrdinal =
            appendRolloverOrdinalCommand(taskResultBuilder, rolloverStrategy);

        nextRolloverDue =
            getEarliestRolloverDueAt(nextRolloverDue, rolloverStrategy, rolledStorageOrdinal);

        activeOrdinalForStrategy.put(
            rolloverStrategy.getShortCode(), rolledStorageOrdinal.getStorageOrdinal());
      }
    }

    // step 3: close the active ordinals that no strategy manages
    for (final StorageOrdinalRecord pendingCloseOrdinal : pendingCloseOrdinals) {
      LOGGER.info(
          "No rollover strategy found for active ordinal: {}, trigger closing ordinal.",
          pendingCloseOrdinal);
      taskResultBuilder.appendCommandRecord(
          StorageOrdinalManagementIntent.CLOSE_ORDINAL,
          managementBehaviours.closeOrdinal(pendingCloseOrdinal));
    }

    return nextRolloverDue;
  }

  private StorageOrdinalRecord appendRolloverOrdinalCommand(
      final TaskResultBuilder taskResultBuilder, final StorageOrdinalRolloverStrategy strategy) {
    return appendRolloverOrdinalCommand(taskResultBuilder, strategy, null);
  }

  private StorageOrdinalRecord appendRolloverOrdinalCommand(
      final TaskResultBuilder taskResultBuilder,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalRecord current) {

    final int nextOrdinal = strategy.getNextStorageOrdinal(current);

    final StorageOrdinalRecord nextOrdinalRecord =
        managementBehaviours.createStorageOrdinal(strategy, nextOrdinal);

    LOGGER.info(
        "Rolling over {} ordinal with {} strategy, new replacement ordinal is {}",
        current,
        strategy.getShortCode(),
        nextOrdinal);

    taskResultBuilder.appendCommandRecord(
        StorageOrdinalManagementIntent.ROLLOVER_ORDINAL, nextOrdinalRecord);
    return nextOrdinalRecord;
  }

  private long getDefaultNextRolloverDueAt() {
    return clock.millis() + DEFAULT_ORDINAL_ROLLOVER_DURATION.toMillis();
  }

  private long getDefaultNextCheckEnabledRolloverDueAt() {
    return clock.millis() + DEFAULT_CHECK_ENABLED_ROLLOVER_DURATION.toMillis();
  }

  private static long getEarliestRolloverDueAt(
      final long currentEarliest,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalRecord storageOrdinal) {
    final long nextRolloverDue = strategy.getNextRolloverDue(storageOrdinal);
    return Math.min(currentEarliest, nextRolloverDue);
  }
}
