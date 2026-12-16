/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.console.ping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.camunda.service.ManagementServices;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The legacy console ping runs only when it is enabled and the Hub ping is not. */
final class PingConsoleRunnerConditionTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(ManagementServices.class, () -> mock(ManagementServices.class))
          .withBean(BrokerTopologyManager.class, () -> mock(BrokerTopologyManager.class))
          .withUserConfiguration(PingConsoleRunner.class);

  @Test
  void shouldNotPingConsoleByDefault() {
    // when - then
    contextRunner.run(context -> assertThat(context).doesNotHaveBean(PingConsoleRunner.class));
  }

  @Test
  void shouldPingConsoleWhenEnabled() {
    // when - then
    contextRunner
        .withPropertyValues("camunda.console.ping.enabled=true")
        .run(context -> assertThat(context).hasSingleBean(PingConsoleRunner.class));
  }

  @Test
  void shouldPingConsoleWhenEnabledAndHubPingDisabled() {
    // when - then
    contextRunner
        .withPropertyValues("camunda.console.ping.enabled=true", "camunda.hub.ping.enabled=false")
        .run(context -> assertThat(context).hasSingleBean(PingConsoleRunner.class));
  }

  @Test
  void shouldPingConsoleWhenEnabledAndHubPingIsEmpty() {
    // when - then
    contextRunner
        .withPropertyValues("camunda.console.ping.enabled=true", "camunda.hub.ping.enabled=")
        .run(context -> assertThat(context).hasSingleBean(PingConsoleRunner.class));
  }

  @Test
  void shouldNotPingConsoleWhenHubPingIsEnabled() {
    // when - then
    contextRunner
        .withPropertyValues("camunda.console.ping.enabled=true", "camunda.hub.ping.enabled=true")
        .run(context -> assertThat(context).doesNotHaveBean(PingConsoleRunner.class));
  }

  @Test
  void shouldTreatTheEnabledFlagAsDataNotAsAnExpression() {
    // given - would turn the condition true if the value were evaluated as SpEL
    final var enabled = "x'=='x'or'";

    // when - then
    contextRunner
        .withPropertyValues("camunda.console.ping.enabled=" + enabled)
        .run(context -> assertThat(context).doesNotHaveBean(PingConsoleRunner.class));
  }
}
