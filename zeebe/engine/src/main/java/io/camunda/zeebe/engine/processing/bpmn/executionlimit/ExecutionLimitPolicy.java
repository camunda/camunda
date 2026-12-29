/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import io.camunda.zeebe.engine.state.executionlimit.ActivationCount;
import java.util.Optional;

final class ExecutionLimitPolicy {

  private ExecutionLimitPolicy() {}

  static Optional<Breach> check(final ActivationCount count, final ExecutionLimits limits) {
    if (!limits.isEnabled()) {
      return Optional.empty();
    }
    if (count.unresolved() > 0) {
      return Optional.of(Breach.BLOCKED);
    }
    if (count.count() <= limits.maxActivations()) {
      return Optional.empty();
    }
    if (count.lastBreach() == 0) {
      return Optional.of(Breach.LIMIT);
    }
    if (count.count() - count.lastBreach() >= limits.retryActivations()) {
      return Optional.of(Breach.RETRY_LIMIT);
    }
    return Optional.empty();
  }

  enum Breach {
    LIMIT,
    RETRY_LIMIT,
    BLOCKED
  }
}
