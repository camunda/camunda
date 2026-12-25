/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.config.StarterProperties.WorkloadModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StarterPropertiesTest {

  private static final String MODEL_VARIABLE = "LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_";

  @Test
  void shouldDeriveMaxInFlightRequestsFromRatePerSecond() {
    // given
    final var properties = new StarterProperties();
    properties.setRate(500);
    properties.setRateDuration(Duration.ofSeconds(1));

    // when
    final var maxInFlight = properties.getMaxInFlightRequests();

    // then
    assertThat(maxInFlight).isEqualTo(5000);
  }

  @Test
  void shouldDeriveMaxInFlightRequestsForNonSecondRateDuration() {
    // given
    final var properties = new StarterProperties();
    properties.setRate(60);
    properties.setRateDuration(Duration.ofMinutes(1));

    // when
    final var maxInFlight = properties.getMaxInFlightRequests();

    // then
    assertThat(maxInFlight).isEqualTo(10);
  }

  @Test
  void shouldAllowAtLeastOneRequestInFlightForVeryLowRates() {
    // given
    final var properties = new StarterProperties();
    properties.setRate(0.001);

    // when
    final var maxInFlight = properties.getMaxInFlightRequests();

    // then
    assertThat(maxInFlight).isEqualTo(1);
  }

  @Test
  void shouldLimitMaxInFlightRequestsToRatePerSecondInClosedWorkloadModel() {
    // given
    final var properties = new StarterProperties();
    properties.setRate(500);
    properties.setWorkloadModel(WorkloadModel.CLOSED);

    // when
    final var maxInFlight = properties.getMaxInFlightRequests();

    // then
    assertThat(maxInFlight).isEqualTo(500);
  }

  @Test
  void shouldReadTheIndexedExtraBpmnModelVariablesUpToTheFirstMissingOne() {
    // given
    final var variables =
        Map.of(
            MODEL_VARIABLE + "0_", "bpmn/a.bpmn",
            MODEL_VARIABLE + "1_", "bpmn/b.bpmn",
            MODEL_VARIABLE + "3_", "bpmn/d.bpmn");

    // when
    final var models = StarterProperties.extraBpmnModelsOfVariables(variables::get);

    // then
    assertThat(models).containsExactly("bpmn/a.bpmn", "bpmn/b.bpmn");
  }

  @Test
  void shouldStopReadingTheExtraBpmnModelVariablesAtABlankOne() {
    // given
    final var variables =
        Map.of(
            MODEL_VARIABLE + "0_", "bpmn/a.bpmn",
            MODEL_VARIABLE + "1_", " ",
            MODEL_VARIABLE + "2_", "bpmn/c.bpmn");

    // when
    final var models = StarterProperties.extraBpmnModelsOfVariables(variables::get);

    // then
    assertThat(models).containsExactly("bpmn/a.bpmn");
  }

  @Test
  void shouldUseTheExtraBpmnModelVariablesWhenNoModelIsBound() {
    // given
    final var properties = new StarterProperties();
    final var variables =
        Map.of(
            MODEL_VARIABLE + "0_", "bpmn/a.bpmn",
            MODEL_VARIABLE + "1_", "bpmn/b.bpmn");

    // when
    final var models = properties.extraBpmnModels(variables::get);

    // then
    assertThat(models).containsExactly("bpmn/a.bpmn", "bpmn/b.bpmn");
  }

  @Test
  void shouldPreferTheBoundExtraBpmnModelsToTheVariables() {
    // given
    final var properties = new StarterProperties();
    properties.setExtraBpmnModels(List.of("bpmn/bound.bpmn"));
    final var variables = Map.of(MODEL_VARIABLE + "0_", "bpmn/a.bpmn");

    // when
    final var models = properties.extraBpmnModels(variables::get);

    // then
    assertThat(models).containsExactly("bpmn/bound.bpmn");
  }

  @Test
  void shouldHaveNoExtraBpmnModelWhenNoneIsBoundAndNoVariableIsSet() {
    // given
    final var properties = new StarterProperties();
    final Map<String, String> variables = Map.of();

    // when
    final var models = properties.extraBpmnModels(variables::get);

    // then
    assertThat(models).isEmpty();
  }
}
