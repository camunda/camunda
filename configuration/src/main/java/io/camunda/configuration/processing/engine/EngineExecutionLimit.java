/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.processing.engine;

import static io.camunda.zeebe.engine.EngineConfiguration.DEFAULT_EXECUTION_LIMIT_MAX_ACTIVATIONS;
import static io.camunda.zeebe.engine.EngineConfiguration.DEFAULT_EXECUTION_LIMIT_RETRY_ACTIVATIONS;

import java.util.Map;

public class EngineExecutionLimit {

  /**
   * Global cap on activations of a BPMN element in a process instance. Defaults to unlimited
   * ({@code Integer.MAX_VALUE}). Zero also disables the cap.
   */
  private int maxActivations = DEFAULT_EXECUTION_LIMIT_MAX_ACTIVATIONS;

  /**
   * Activations allowed after resolving an execution limit incident, including the resumed
   * activation. Defaults to 100; zero imposes no cap.
   */
  private int retryActivations = DEFAULT_EXECUTION_LIMIT_RETRY_ACTIVATIONS;

  /** Activation caps by BPMN element type, overriding the global engine cap for those types. */
  private Map<String, Integer> maxActivationsByType = Map.of();

  public int getMaxActivations() {
    return maxActivations;
  }

  public void setMaxActivations(final int maxActivations) {
    this.maxActivations = requireNonNegative("max-activations", maxActivations);
  }

  public int getRetryActivations() {
    return retryActivations;
  }

  public void setRetryActivations(final int retryActivations) {
    this.retryActivations = requireNonNegative("retry-activations", retryActivations);
  }

  public Map<String, Integer> getMaxActivationsByType() {
    return maxActivationsByType;
  }

  public void setMaxActivationsByType(final Map<String, Integer> maxActivationsByType) {
    maxActivationsByType.forEach(
        (type, limit) -> requireNonNegative("max-activations-by-type[" + type + "]", limit));
    this.maxActivationsByType = Map.copyOf(maxActivationsByType);
  }

  private static int requireNonNegative(final String property, final int limit) {
    if (limit < 0) {
      throw new IllegalArgumentException(
          "camunda.processing.engine.execution-limit."
              + property
              + " must not be negative: "
              + limit);
    }
    return limit;
  }
}
