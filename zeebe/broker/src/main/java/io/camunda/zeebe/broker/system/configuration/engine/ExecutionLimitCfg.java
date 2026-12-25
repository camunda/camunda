/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration.engine;

import static io.camunda.zeebe.engine.EngineConfiguration.DEFAULT_EXECUTION_LIMIT_MAX_ACTIVATIONS;
import static io.camunda.zeebe.engine.EngineConfiguration.DEFAULT_EXECUTION_LIMIT_RETRY_ACTIVATIONS;

import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

public final class ExecutionLimitCfg {
  private int maxActivations = DEFAULT_EXECUTION_LIMIT_MAX_ACTIVATIONS;
  private int retryActivations = DEFAULT_EXECUTION_LIMIT_RETRY_ACTIVATIONS;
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
    this.maxActivationsByType = Map.copyOf(maxActivationsByType);
  }

  Map<BpmnElementType, Integer> parseMaxActivationsByType() {
    final var limits = new EnumMap<BpmnElementType, Integer>(BpmnElementType.class);
    for (final var entry : maxActivationsByType.entrySet()) {
      final var property = "max-activations-by-type[" + entry.getKey() + "]";
      final var type = parseElementType(entry.getKey(), property);
      if (limits.putIfAbsent(type, requireNonNegative(property, entry.getValue())) != null) {
        throw new IllegalArgumentException(
            "execution-limit." + property + " is a duplicate cap for BPMN element type " + type);
      }
    }
    return limits;
  }

  private static BpmnElementType parseElementType(final String name, final String property) {
    final var normalized = normalize(name);
    for (final var type : BpmnElementType.values()) {
      if (normalize(type.name()).equals(normalized)) {
        return switch (type) {
          case UNSPECIFIED,
              PROCESS,
              SEQUENCE_FLOW,
              AD_HOC_SUB_PROCESS_INNER_INSTANCE,
              MULTI_INSTANCE_BODY ->
              throw new IllegalArgumentException(
                  "execution-limit." + property + " does not count BPMN element type " + type);
          default -> type;
        };
      }
    }
    throw new IllegalArgumentException(
        "execution-limit." + property + " is not a BPMN element type");
  }

  private static String normalize(final String name) {
    return name.replace("-", "").replace("_", "").toUpperCase(Locale.ROOT);
  }

  private static int requireNonNegative(final String property, final int limit) {
    if (limit < 0) {
      throw new IllegalArgumentException(
          "execution-limit." + property + " must not be negative: " + limit);
    }
    return limit;
  }
}
