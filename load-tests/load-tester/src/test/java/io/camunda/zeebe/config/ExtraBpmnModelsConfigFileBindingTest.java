/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Binds the real {@code application.yaml} together with a config file loaded through {@code
 * SPRING_CONFIG_ADDITIONALLOCATION}, the way the Helm chart configures the starter in a pod: it
 * renders the extra resources into the {@code load-test-config} ConfigMap and mounts it. {@link
 * ConfigTest} does not load {@code application.yaml}, so it cannot catch a list that fails to
 * override the default.
 */
class ExtraBpmnModelsConfigFileBindingTest {

  /**
   * The data of the load-test-config ConfigMap for the realistic scenario, as the chart renders it.
   */
  private static final String CHART_RENDERED_CONFIG =
      """
      # Extra configuration for the load test applications
      load-tester:
        starter:
          extra-bpmn-models:
          - bpmn/realistic/refundingProcess.bpmn
          - bpmn/realistic/determineFraudRatingConfidence.dmn
      """;

  @TempDir private Path configDirectory;

  @Test
  void shouldBindExtraBpmnModelsFromConfigFile() throws IOException {
    // given
    final var runner = withConfigFile(CHART_RENDERED_CONFIG);

    // when / then
    runner.run(
        context ->
            assertThat(extraBpmnModels(context))
                .containsExactly(
                    "bpmn/realistic/refundingProcess.bpmn",
                    "bpmn/realistic/determineFraudRatingConfidence.dmn"));
  }

  @Test
  void shouldKeepApplicationYamlDefaultsForOtherStarterProperties() throws IOException {
    // given
    final var runner = withConfigFile(CHART_RENDERED_CONFIG);

    // when / then
    runner.run(
        context -> {
          final var starter = context.getBean(LoadTesterProperties.class).getStarter();
          assertThat(starter.getExtraBpmnModels()).hasSize(2);
          assertThat(starter.getProcessId()).isEqualTo("benchmark");
          assertThat(starter.getBpmnXmlPath()).isEqualTo("bpmn/one_task.bpmn");
        });
  }

  @Test
  void shouldKeepPathWithCommaAsOneEntry() throws IOException {
    // given
    final var runner =
        withConfigFile(
            """
            load-tester:
              starter:
                extra-bpmn-models:
                - "bpmn/a,b.bpmn"
                - bpmn/c.dmn
            """);

    // when / then
    runner.run(
        context ->
            assertThat(extraBpmnModels(context)).containsExactly("bpmn/a,b.bpmn", "bpmn/c.dmn"));
  }

  @Test
  void shouldHaveNoExtraBpmnModelsWithoutConfigFile() {
    // given
    final var runner = withEnvironment(Map.of());

    // when / then
    runner.run(context -> assertThat(extraBpmnModels(context)).isEmpty());
  }

  private ApplicationContextRunner withConfigFile(final String content) throws IOException {
    final var configFile =
        Files.writeString(configDirectory.resolve("load-test-config.yaml"), content);
    return withEnvironment(Map.of("SPRING_CONFIG_ADDITIONALLOCATION", configFile.toString()));
  }

  /**
   * Adds the variables as a {@link SystemEnvironmentPropertySource}, so that Boot maps their names
   * to property names like it does for the real environment. It has to be registered before the
   * config data is loaded, because that is when the additional location is read.
   */
  private static ApplicationContextRunner withEnvironment(final Map<String, Object> environment) {
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(
                        new SystemEnvironmentPropertySource("test-systemEnvironment", environment)))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(PropertiesConfiguration.class);
  }

  private static List<String> extraBpmnModels(final ApplicationContext context) {
    return context.getBean(LoadTesterProperties.class).getStarter().getExtraBpmnModels();
  }

  @Configuration
  @EnableConfigurationProperties(LoadTesterProperties.class)
  static class PropertiesConfiguration {}
}
