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
 * On partition 1, when archiverless is enabled or the state holds a storage ordinal, appends {@code
 * ROLLOVER_ORDINAL} commands. First, it rolls over each active storage ordinal that its strategy
 * reports as due. Then it issues a first storage ordinal for each strategy that has no active one.
 * Last, it appends a {@code CLOSE_ORDINAL} command for each active storage ordinal that no strategy
 * manages. It reschedules itself after each run, at the earliest time at which a storage ordinal is
 * due. When archiverless is disabled and the state holds no storage ordinal, a run does nothing and
 * the scheduler stops until the next recovery or resume.
 */
public class StorageOrdinalRolloverExecutionScheduler implements StreamProcessorLifecycleAware {
  private static final Duration DEFAULT_ORDINAL_ROLLOVER_DURATION =
      Duration.ofMillis(10_000); //  Duration.ofHours(3);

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
    if (context.getPartitionId() != Protocol.DEPLOYMENT_PARTITION) {
      return;
    }
    processingContext = context;
    schedule(0L);
  }

  @Override
  public void onResumed() {
    if (processingContext == null) {
      // not the partition that manages the storage ordinals
      return;
    }
    schedule(0L);
  }

  private void schedule(final long next) {
    processingContext.getScheduleService().runAtAsync(next, this::rollover);
  }

  private TaskResult rollover(final TaskResultBuilder taskResultBuilder) {
    // the state is read here and not in schedule(), because only the task runs on the thread that
    // can read the scheduled task state
    // TODO: this should check in management state (ordinal meta state) to see if the gate is
    //  enabled, and if not, check if it should be enabled
    if (!config.isArchiverlessEnabled() && !managementBehaviours.hasManagementStorageOrdinal()) {
      // if archiverless is not enabled and there is no remaining management storage ordinal means
      // all existing ordinal lifecycle has ended, no need to schedule the rollover processor
      return taskResultBuilder.build();
    }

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
    final List<StorageOrdinalRecord> pendingCloseOrdinals = new ArrayList<>();

    // TODO: @yohanfernando >> first check the active ordinals via ordinal state (step 1 below)
    // step 1: roll over the active ordinals that are due
    final List<PersistedStorageOrdinal> activeOrdinals = managementBehaviours.getActiveOrdinals();
    for (final PersistedStorageOrdinal activeOrdinal : activeOrdinals) {
      final StorageOrdinalRecord activeOrdinalRecord = managementBehaviours.wrap(activeOrdinal);

      final Optional<StorageOrdinalRolloverStrategy> maybeRolloverStrategy =
          managementBehaviours.maybeGetRolloverUsingStrategy(activeOrdinalRecord);

      if (maybeRolloverStrategy.isPresent()) {
        final StorageOrdinalRolloverStrategy rolloverStrategy = maybeRolloverStrategy.get();

        // TODO: @yohanfernando >> a run that starts before the previous rollover command is
        //  processed reads the same active ordinal and issues the same replacement again. Carry
        //  the replaced ordinal in the command and reject a stale command in the processor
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

    // TODO: @yohanfernando >> then get all active rollover strategies, and check if there is
    //  an active ordinal for them, if not issue new (step 2 below).
    //  THESE ARE NET NEW ORDINALS, and should be done in two stages:
    //  a) get all definition scoped ordinals AND issue new ordinals
    //  b) get active general ordinal rollover strategy (should only be one) AND issue new ordinals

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

    // TODO: @yohanfernando >> check if this ordinal already exist & reuse (could be issued
    //  previously i.e fixed pool)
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

  private static long getEarliestRolloverDueAt(
      final long currentEarliest,
      final StorageOrdinalRolloverStrategy strategy,
      final StorageOrdinalRecord storageOrdinal) {
    final long nextRolloverDue = strategy.getNextRolloverDue(storageOrdinal);
    return Math.min(currentEarliest, nextRolloverDue);
  }
}
