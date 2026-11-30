/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import org.jspecify.annotations.NullMarked;

@NullMarked
@FunctionalInterface
public interface DistributionFinishedHandler {

  /** Called on the distributing partition once every partition acknowledged the command. */
  void onDistributionFinished(long distributionKey, CommandDistributionRecord distribution);
}
