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
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalManagementCloseProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalManagementRolloverProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverExecutionScheduler;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverStrategyFactory;
import io.camunda.zeebe.engine.processing.storageordinals.partition.StorageOrdinalPartitionActivateProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.partition.StorageOrdinalPartitionBehaviours;
import io.camunda.zeebe.engine.processing.storageordinals.partition.StorageOrdinalPartitionCloseProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalPartitionState;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalManagementState;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalPartitionIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.time.InstantSource;
import java.util.List;
import java.util.function.Supplier;

/** Registers the storage ordinal processors and the rollover scheduler. */
public final class StorageOrdinalSetupProcessor {

  private StorageOrdinalSetupProcessor() {}

  public static void addStorageOrdinalProcessors(
      final MutableStorageOrdinalManagementState managementState,
      final StorageOrdinalPartitionState partitionState,
      final int partitionId,
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final KeyGenerator keyGenerator,
      final EngineConfiguration config,
      final InstantSource clock) {

    final List<StorageOrdinalRolloverStrategy> rolloverStrategies =
        StorageOrdinalRolloverStrategyFactory.getEnabledStrategies(config, clock);

    // any processing in stream processor threads uses this management behaviors instance
    final StorageOrdinalManagementBehaviours processingManagementBehaviours =
        new StorageOrdinalManagementBehaviours(managementState, rolloverStrategies, clock);

    // the scheduler runs outside the stream processor thread, so it reads the scheduled task state
    final StorageOrdinalManagementBehaviours scheduledTasksManagementBehaviours =
        new StorageOrdinalManagementBehaviours(
            scheduledTaskStateFactory.get().getStorageOrdinalManagementState(),
            rolloverStrategies,
            clock);

    final StorageOrdinalPartitionBehaviours partitionBehaviours =
        new StorageOrdinalPartitionBehaviours(partitionState, partitionId);

    typedRecordProcessors
        .withListener(
            new StorageOrdinalRolloverExecutionScheduler(
                scheduledTasksManagementBehaviours, config, clock))
        .onCommand(
            ValueType.STORAGE_ORDINAL_MANAGEMENT,
            StorageOrdinalManagementIntent.ROLLOVER,
            new StorageOrdinalManagementRolloverProcessor(
                processingManagementBehaviours, writers, keyGenerator))
        .onCommand(
            ValueType.STORAGE_ORDINAL_MANAGEMENT,
            StorageOrdinalManagementIntent.CLOSE,
            new StorageOrdinalManagementCloseProcessor(
                processingManagementBehaviours, writers, keyGenerator))
        .onCommand(
            ValueType.STORAGE_ORDINAL_PARTITION,
            StorageOrdinalPartitionIntent.ACTIVATE,
            new StorageOrdinalPartitionActivateProcessor(partitionBehaviours, writers))
        .onCommand(
            ValueType.STORAGE_ORDINAL_PARTITION,
            StorageOrdinalPartitionIntent.CLOSE,
            new StorageOrdinalPartitionCloseProcessor(partitionBehaviours, writers));
  }
}
