/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalClosingProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverExecutionScheduler;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverStrategyFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.time.InstantSource;
import java.util.List;
import java.util.function.Supplier;

/** Registers the storage ordinal processors and the rollover scheduler. */
public final class StorageOrdinalSetupProcessor {

  private StorageOrdinalSetupProcessor() {}

  public static void addStorageOrdinalProcessors(
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final KeyGenerator keyGenerator,
      final EngineConfiguration config,
      final InstantSource clock) {

    final List<StorageOrdinalRolloverStrategy> rolloverStrategies =
        StorageOrdinalRolloverStrategyFactory.getEnabledStrategies(config, clock);

    // the scheduler runs outside the stream processor thread, so it reads the scheduled task state
    // TODO: @yohanfernando >> add two management states, one for schedular and one for processing
    final StorageOrdinalManagementBehaviours managementBehaviours =
        new StorageOrdinalManagementBehaviours(
            scheduledTaskStateFactory.get().getStorageOrdinalManagementState(),
            rolloverStrategies,
            clock);

    // TODO: @yohanfernando >> Add a way to gate any archiverless processors or scheduling running
    // TODO: @yohanfernando >> Add a initialiser that would see if archiverless can be switched
    //  on, and update the management state accordingly

    // TODO: @yohanfernando >> Add an ordinal management processor to flip through other
    //  statuses and manage transitions accordingly

    typedRecordProcessors
        .withListener(
            new StorageOrdinalRolloverExecutionScheduler(managementBehaviours, config, clock))
        .onCommand(
            ValueType.STORAGE_ORDINAL,
            StorageOrdinalManagementIntent.ROLLOVER_ORDINAL,
            new StorageOrdinalRolloverProcessor(writers, keyGenerator))
        .onCommand(
            ValueType.STORAGE_ORDINAL,
            StorageOrdinalManagementIntent.CLOSE_ORDINAL,
            new StorageOrdinalClosingProcessor(writers, keyGenerator));
  }
}
