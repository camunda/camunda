/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.spring.properties.CamundaClientProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class EffectiveConfigLoggerTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class);

  @Test
  void shouldDescribeTheSettingsOfTheStarterAndTheClient() {
    // given
    final var logger = new EffectiveConfigLogger();

    // when
    runner
        .withPropertyValues(
            "load-tester.starter.threads=7",
            "load-tester.starter.payload-path=bpmn/other_payload.json",
            "load-tester.starter.duration-limit=900",
            "camunda.client.rest-address=http://gateway:8080",
            "camunda.client.prefer-rest-over-grpc=true",
            "camunda.client.worker.defaults.max-jobs-active=32")
        .run(
            context -> {
              final var description = logger.describe(context);

              // then
              assertThat(description)
                  .contains("\"threads\":7")
                  .contains("\"payloadPath\":\"bpmn/other_payload.json\"")
                  .contains("\"durationLimit\":900")
                  .contains("\"restAddress\":\"http://gateway:8080\"")
                  .contains("\"preferRestOverGrpc\":true")
                  .contains("\"maxJobsActive\":32");
            });
  }

  @Test
  void shouldNotDescribeTheSecretsOfTheClient() {
    // given
    final var logger = new EffectiveConfigLogger();

    // when
    runner
        .withPropertyValues(
            "camunda.client.auth.client-secret=the-client-secret",
            "camunda.client.auth.password=the-password",
            "camunda.client.rest-address=http://user:the-uri-password@gateway:8080",
            "camunda.client.grpc-address=http://gateway:26500?token=the-query-token")
        .run(
            context -> {
              final var description = logger.describe(context);

              // then
              assertThat(description)
                  .doesNotContain("the-client-secret")
                  .doesNotContain("the-password")
                  .doesNotContain("the-uri-password")
                  .doesNotContain("the-query-token");
            });
  }

  @Configuration
  @EnableConfigurationProperties({LoadTesterProperties.class, CamundaClientProperties.class})
  static class PropertiesConfiguration {}
}
