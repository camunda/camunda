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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig
@ContextConfiguration(
    classes = EffectiveConfigListenerApplicationYamlTest.class,
    initializers = ConfigDataApplicationContextInitializer.class)
@ActiveProfiles("starter")
@TestPropertySource(
    properties = {
      "camunda.client.auth.client-secret=" + EffectiveConfigListenerApplicationYamlTest.SECRET,
      "camunda.client.auth.password=" + EffectiveConfigListenerApplicationYamlTest.SECRET
    })
class EffectiveConfigListenerApplicationYamlTest {

  static final String SECRET = "s3cr3t-sentinel";

  @Autowired private ConfigurableEnvironment environment;

  @Test
  void shouldDescribeTheValuesOfTheApplicationYamlWithoutSecrets() {
    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.threads=2",
            "load-tester.starter.max-in-flight-requests=3000",
            "load-tester.monitor-data-availability-interval=250ms",
            "camunda.client.rest-address=http://localhost:8080",
            "camunda.client.grpc-address=http://localhost:26500",
            "camunda.client.execution-threads=0",
            "camunda.client.max-http-connections=100",
            "camunda.client.worker.defaults.max-jobs-active=30",
            "camunda.client.auth.method=none");
    assertThat(description)
        .doesNotContain("client-secret")
        .doesNotContain("password")
        .doesNotContain(SECRET)
        .doesNotContain("demo");
  }

  @Test
  void shouldDescribeTheNamedClientsOfTheApplicationYaml() {
    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("camunda.clients.main.primary=true", "camunda.clients.query.primary=false");
  }

  @Test
  void shouldPinTheListenerToInfoSoTheLineShowsAtTheDefaultLogLevel() {
    // when
    final var level =
        environment.getProperty("logging.level.io.camunda.zeebe.config.EffectiveConfigListener");

    // then
    assertThat(level).isEqualTo("INFO");
  }

  private static List<String> entriesOf(final String description) {
    return List.of(description.split(", "));
  }
}
