/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.engine.EngineConfiguration;
import java.time.InstantSource;
import java.util.List;

/** Creates the rollover strategies that the engine configuration enables. */
public final class StorageOrdinalRolloverStrategyFactory {

  private StorageOrdinalRolloverStrategyFactory() {}

  /** Returns the rollover strategies that are enabled in the given configuration. */
  public static List<StorageOrdinalRolloverStrategy> getEnabledStrategies(
      final EngineConfiguration config, final InstantSource clock) {
    return List.of(
        new FixedStorageOrdinalRolloverStrategy(config.getFixedStorageOrdinals(), clock));
  }
}
