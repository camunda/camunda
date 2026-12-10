/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.storageordinals.rollover.StorageOrdinalRolloverExecutionScheduler;
import io.camunda.zeebe.engine.processing.storageordinals.rollover.StorageOrdinalRolloverProcessor;
import io.camunda.zeebe.engine.processing.storageordinals.rollover.StorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.processing.storageordinals.rollover.StorageOrdinalRolloverStrategyFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.time.InstantSource;
import java.util.List;

/** Registers the storage ordinal processors and the rollover scheduler. */
public final class StorageOrdinalSetupProcessor {

  private StorageOrdinalSetupProcessor() {}

  public static void addStorageOrdinalProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final Writers writers,
      final KeyGenerator keyGenerator,
      final EngineConfiguration config,
      final InstantSource clock) {

    final List<StorageOrdinalRolloverStrategy> rolloverStrategies =
        StorageOrdinalRolloverStrategyFactory.getEnabledStrategies(config);

    final StorageOrdinalManagementBehaviours managementBehaviours =
        new StorageOrdinalManagementBehaviours(rolloverStrategies, clock);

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
            StorageOrdinalIntent.ROLLOVER_ORDINAL,
            new StorageOrdinalRolloverProcessor(writers, keyGenerator));
  }
}
