/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
record ExecutionLimits(long maxActivations, long retryActivations) {

  private static final long UNLIMITED = Long.MAX_VALUE;
  private static final ExecutionLimits DISABLED = new ExecutionLimits(UNLIMITED, UNLIMITED);

  static ExecutionLimits resolve(
      final ExecutableFlowNode element, final EngineConfiguration configuration) {
    final var source =
        element instanceof final ExecutableMultiInstanceBody body
            ? body.getInnerActivity()
            : element;
    final var configuredByType =
        configuration.getExecutionLimitMaxActivationsByType().get(source.getElementType());
    final int configuredMax =
        configuredByType == null
            ? configuration.getExecutionLimitMaxActivations()
            : configuredByType;
    final long engineMax =
        configuredMax == Integer.MAX_VALUE ? UNLIMITED : zeroAsUnlimited(configuredMax);
    final var definition = source.getExecutionLimit();
    final long max = Math.min(engineMax, bpmnValueOrUnlimited(definition.maxActivations()));
    if (max == UNLIMITED) {
      return DISABLED;
    }

    final long engineRetry = zeroAsUnlimited(configuration.getExecutionLimitRetryActivations());
    return new ExecutionLimits(
        max, Math.min(engineRetry, bpmnValueOrUnlimited(definition.retryActivations())));
  }

  boolean isEnabled() {
    return maxActivations != UNLIMITED;
  }

  private static long zeroAsUnlimited(final int value) {
    return value == 0 ? UNLIMITED : value;
  }

  private static long bpmnValueOrUnlimited(final @Nullable Integer value) {
    return value == null ? UNLIMITED : zeroAsUnlimited(value);
  }
}
