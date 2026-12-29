/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.processing.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.configuration.processing.Engine;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class EngineExecutionLimitTest {

  private static final String PREFIX = "camunda.processing.engine.execution-limit.";

  @Test
  void shouldUseDefaults() {
    // given
    final var engine = new Engine();

    // when
    final var limits = engine.getExecutionLimit();

    // then
    assertThat(limits.getMaxActivations()).isEqualTo(Integer.MAX_VALUE);
    assertThat(limits.getRetryActivations()).isEqualTo(100);
    assertThat(limits.getMaxActivationsByType()).isEmpty();
  }

  @Test
  void shouldBindActivationLimits() {
    // given
    final var source =
        new MapConfigurationPropertySource(
            Map.of(
                PREFIX + "max-activations", "0",
                PREFIX + "retry-activations", "5",
                PREFIX + "max-activations-by-type[SERVICE_TASK]", "12"));

    // when
    final var limits = bind(source).getExecutionLimit();

    // then
    assertThat(limits.getMaxActivations()).isZero();
    assertThat(limits.getRetryActivations()).isEqualTo(5);
    assertThat(limits.getMaxActivationsByType())
        .containsExactlyEntriesOf(Map.of("SERVICE_TASK", 12));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "maxActivations=20",
        "retry-activations=5",
        "max-activations-by-type.service-task=12"
      })
  void shouldRejectLegacyExecutionLimitsAtStartup(final String property) {
    // given
    final var runner =
        brokerContext()
            .withPropertyValues("zeebe.broker.experimental.engine.executionLimit." + property);

    // when / then
    runner.run(
        context ->
            assertThat(context.getStartupFailure())
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasStackTraceContaining("Configure execution limits under " + PREFIX));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"max-activations", "retry-activations", "max-activations-by-type[SERVICE_TASK]"})
  void shouldRejectNegativeActivationLimit(final String property) {
    // given
    final var source = new MapConfigurationPropertySource(Map.of(PREFIX + property, "-1"));

    // when / then
    assertThatThrownBy(() -> bind(source))
        .isInstanceOf(BindException.class)
        .hasRootCauseMessage(PREFIX + property + " must not be negative: -1");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "not-a-type",
        "PROCESS",
        "sequence-flow",
        "UNSPECIFIED",
        "ad_hoc_sub_process_inner_instance",
        "multi-instance-body"
      })
  void shouldRejectUnknownOrUncountedExecutionLimitType(final String type) {
    // given
    final var runner =
        brokerContext().withPropertyValues(PREFIX + "max-activations-by-type[" + type + "]=5");

    // when / then
    runner.run(
        context ->
            assertThatThrownBy(
                    () ->
                        context
                            .getBean(BrokerBasedProperties.class)
                            .getExperimental()
                            .getEngine()
                            .createEngineConfiguration())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-activations-by-type[" + type + "]"));
  }

  @Test
  void shouldPassUnifiedExecutionLimitsToTheEngine() {
    // given
    final var runner =
        brokerContext()
            .withPropertyValues(
                PREFIX + "max-activations=20",
                PREFIX + "retry-activations=5",
                PREFIX + "max-activations-by-type.service-task=12");

    // when / then
    runner.run(
        context -> {
          final var config =
              context
                  .getBean(BrokerBasedProperties.class)
                  .getExperimental()
                  .getEngine()
                  .createEngineConfiguration();
          assertThat(config.getExecutionLimitMaxActivations()).isEqualTo(20);
          assertThat(config.getExecutionLimitRetryActivations()).isEqualTo(5);
          assertThat(config.getExecutionLimitMaxActivationsByType()).hasSize(1).containsValue(12);
        });
  }

  private static ApplicationContextRunner brokerContext() {
    return new ApplicationContextRunner()
        .withUserConfiguration(
            UnifiedConfiguration.class,
            BrokerBasedPropertiesOverride.class,
            UnifiedConfigurationHelper.class)
        .withPropertyValues("spring.profiles.active=broker");
  }

  private static Engine bind(final MapConfigurationPropertySource source) {
    final var engine = new Engine();
    new Binder(source).bind("camunda.processing.engine", Bindable.ofInstance(engine));
    return engine;
  }
}
