/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Binds the real {@code application.yaml} against an environment variable, the way the Helm chart
 * configures the starter in a pod. {@link ConfigTest} does not load {@code application.yaml}, so it
 * cannot catch a broken environment variable mapping.
 */
class ExtraBpmnModelsEnvBindingTest {

  private static final String EXTRA_BPMN_MODELS_ENV = "LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS";

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withUserConfiguration(PropertiesConfiguration.class);

  @Test
  void shouldBindCommaSeparatedEnvVarToExtraBpmnModels() {
    // given
    final var runner = withEnvironment(Map.of(EXTRA_BPMN_MODELS_ENV, "bpmn/a.bpmn,bpmn/b.dmn"));

    // when / then
    runner.run(
        context ->
            assertThat(extraBpmnModels(context)).containsExactly("bpmn/a.bpmn", "bpmn/b.dmn"));
  }

  @Test
  void shouldTrimWhitespaceAroundEntries() {
    // given
    final var runner = withEnvironment(Map.of(EXTRA_BPMN_MODELS_ENV, "bpmn/a.bpmn, bpmn/b.dmn"));

    // when / then
    runner.run(
        context ->
            assertThat(extraBpmnModels(context)).containsExactly("bpmn/a.bpmn", "bpmn/b.dmn"));
  }

  @Test
  void shouldHaveNoExtraBpmnModelsWhenEnvVarIsUnset() {
    // given
    final var runner = withEnvironment(Map.of());

    // when / then
    runner.run(context -> assertThat(extraBpmnModels(context)).isEmpty());
  }

  /**
   * Adds the variables as a {@link SystemEnvironmentPropertySource}, so that Boot maps their names
   * to property names like it does for the real environment. A plain map source would not bind
   * {@code LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS} and the test would prove nothing.
   */
  private ApplicationContextRunner withEnvironment(final Map<String, Object> environment) {
    return contextRunner.withInitializer(
        context ->
            context
                .getEnvironment()
                .getPropertySources()
                .addFirst(
                    new SystemEnvironmentPropertySource("test-systemEnvironment", environment)));
  }

  private static List<String> extraBpmnModels(final ApplicationContext context) {
    return context.getBean(LoadTesterProperties.class).getStarter().getExtraBpmnModels();
  }

  @Configuration
  @EnableConfigurationProperties(LoadTesterProperties.class)
  static class PropertiesConfiguration {}
}
