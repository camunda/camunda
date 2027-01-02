/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Reads the log levels from the real {@code application.yaml}. */
class LogLevelBindingTest {

  private static final String OWN_PACKAGES = "io.camunda.zeebe";

  @Test
  void shouldLogOwnPackagesAtInfoAndLibrariesAtWarnByDefault() {
    // given
    final var runner = withEnvironment(Map.of());

    // when / then
    runner.run(
        context ->
            assertThat(logLevels(context))
                .containsEntry("root", "WARN")
                .containsEntry(OWN_PACKAGES, "INFO"));
  }

  @Test
  void shouldOverrideRootAndOwnPackagesWithLogLevelEnvVar() {
    // given
    final var runner = withEnvironment(Map.of("LOG_LEVEL", "DEBUG"));

    // when / then
    runner.run(
        context ->
            assertThat(logLevels(context))
                .containsEntry("root", "DEBUG")
                .containsEntry(OWN_PACKAGES, "DEBUG"));
  }

  /**
   * Replaces the environment variables of the test process, so that a {@code LOG_LEVEL} set on the
   * machine that runs the tests has no effect.
   */
  private ApplicationContextRunner withEnvironment(final Map<String, Object> environment) {
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .replace(
                        SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(
                            SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)))
        .withInitializer(new ConfigDataApplicationContextInitializer());
  }

  private static Map<String, String> logLevels(final ApplicationContext context) {
    return Binder.get(context.getEnvironment())
        .bind("logging.level", Bindable.mapOf(String.class, String.class))
        .get();
  }
}
