/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableActivity;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableLoopCharacteristics;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutionLimit;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class ExecutionLimitsTest {

  @Test
  void shouldDisableDefaultLimitWithoutIgnoringExplicitBpmnLimit() {
    // given
    final var activity = new ExecutableActivity("task");
    activity.setElementType(BpmnElementType.SERVICE_TASK);
    final var config = new EngineConfiguration();

    // when / then
    assertThat(ExecutionLimits.resolve(activity, config).maxActivations())
        .isEqualTo(Long.MAX_VALUE);

    activity.setExecutionLimit(new ExecutionLimit(Integer.MAX_VALUE, 2));
    assertThat(ExecutionLimits.resolve(activity, config))
        .isEqualTo(new ExecutionLimits(Integer.MAX_VALUE, 2));
  }

  @Test
  void shouldUseTheStricterValueForEachAttributeAndPreferEngineTypeOverrides() {
    // given
    final var activity = new ExecutableActivity("task");
    activity.setElementType(BpmnElementType.SERVICE_TASK);
    activity.setExecutionLimit(new ExecutionLimit(6, 8));
    final var config =
        new EngineConfiguration()
            .setExecutionLimitMaxActivations(2)
            .setExecutionLimitMaxActivationsByType(Map.of(BpmnElementType.SERVICE_TASK, 7))
            .setExecutionLimitRetryActivations(3);

    // when / then
    assertThat(ExecutionLimits.resolve(activity, config)).isEqualTo(new ExecutionLimits(6, 3));
  }

  @Test
  void shouldUseEngineLimitsWhenBpmnZerosOverrideFiniteProcessDefaults() {
    // given
    final var activity = new ExecutableActivity("task");
    activity.setElementType(BpmnElementType.SERVICE_TASK);
    activity.setExecutionLimit(new ExecutionLimit(0, 0).orElse(new ExecutionLimit(2, 1)));
    final var config = new EngineConfiguration();

    // when / then
    assertThat(ExecutionLimits.resolve(activity, config).isEnabled()).isFalse();

    config.setExecutionLimitMaxActivations(5).setExecutionLimitRetryActivations(3);
    assertThat(ExecutionLimits.resolve(activity, config)).isEqualTo(new ExecutionLimits(5, 3));
  }

  @Test
  void shouldUseInnerActivityLimitsAndTypeForTheMultiInstanceBody() {
    // given
    final var activity = new ExecutableActivity("task");
    activity.setElementType(BpmnElementType.SERVICE_TASK);
    activity.setExecutionLimit(new ExecutionLimit(5, 2));
    final var body =
        new ExecutableMultiInstanceBody(
            "task", Mockito.mock(ExecutableLoopCharacteristics.class), activity);
    body.setElementType(BpmnElementType.MULTI_INSTANCE_BODY);
    final var config =
        new EngineConfiguration()
            .setExecutionLimitMaxActivations(1)
            .setExecutionLimitMaxActivationsByType(Map.of(BpmnElementType.SERVICE_TASK, 0))
            .setExecutionLimitRetryActivations(0);

    // when / then
    assertThat(ExecutionLimits.resolve(body, config)).isEqualTo(new ExecutionLimits(5, 2));
  }
}
