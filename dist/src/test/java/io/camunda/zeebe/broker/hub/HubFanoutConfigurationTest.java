/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.port.RequestAuthenticator;
import io.camunda.zeebe.engine.api.HubFanout;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

final class HubFanoutConfigurationTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(UnifiedConfiguration.class)
          .withUserConfiguration(HubFanoutConfiguration.class);

  @Test
  void shouldConnectNoHubWithoutABaseUrl() {
    // when - then
    contextRunner
        .withBean(Camunda.class, () -> camundaWithBaseUrl(null))
        .run(
            context -> {
              assertThat(context).getBean(FanoutFactory.class).isSameAs(HubFanout.NOT_CONNECTED);
              assertThat(context).doesNotHaveBean(RequestAuthenticator.class);
            });
  }

  @Test
  void shouldConnectToHubWithTheStubAuthenticator() {
    // when - then
    contextRunner
        .withBean(Camunda.class, () -> camundaWithBaseUrl("https://hub.example.com"))
        .run(
            context -> {
              assertThat(context).getBean(FanoutFactory.class).isNotSameAs(HubFanout.NOT_CONNECTED);
              assertThat(
                      HubFanoutConfiguration.requestAuthenticator(
                          context.getBeanProvider(RequestAuthenticator.class)))
                  .isInstanceOf(UnauthenticatedHubRequests.class);
            });
  }

  @Test
  void shouldUseARequestAuthenticatorFromOutside() {
    // given
    final var authenticator = new FixedHeader();

    // when - then
    contextRunner
        .withBean(Camunda.class, () -> camundaWithBaseUrl("https://hub.example.com"))
        .withBean(RequestAuthenticator.class, () -> authenticator)
        .run(
            context -> {
              assertThat(context).getBean(FanoutFactory.class).isNotSameAs(HubFanout.NOT_CONNECTED);
              assertThat(
                      HubFanoutConfiguration.requestAuthenticator(
                          context.getBeanProvider(RequestAuthenticator.class)))
                  .isSameAs(authenticator);
            });
  }

  @Test
  void shouldRefuseToOpenAnInboxWithoutHub() {
    // when - then
    assertThatThrownBy(() -> HubFanout.NOT_CONNECTED.inbox("tenant-a"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("tenant-a")
        .hasMessageContaining("camunda.hub.base-url");
  }

  private static Camunda camundaWithBaseUrl(final String baseUrl) {
    final var camunda = new Camunda();
    camunda.getHub().setBaseUrl(baseUrl);
    return camunda;
  }

  private static final class FixedHeader implements RequestAuthenticator {

    @Override
    public void applyCredentials(final BiConsumer<String, String> header) {
      header.accept("Authorization", "Bearer test");
    }

    @Override
    public boolean shouldRetryRequest(final int statusCode) {
      return false;
    }
  }
}
