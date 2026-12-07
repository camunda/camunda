/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.hub;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.port.RequestAuthenticator;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

final class HubFanoutConfigurationTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(Camunda.class, HubFanoutConfigurationTest::camundaWithBaseUrl)
          .withBean(UnifiedConfiguration.class)
          .withUserConfiguration(HubFanoutConfiguration.class);

  @Test
  void shouldConnectNoHubWithoutABaseUrl() {
    // when - then
    contextRunner.run(
        context -> {
          assertThat(context).doesNotHaveBean(FanoutFactory.class);
          assertThat(context).doesNotHaveBean(RequestAuthenticator.class);
        });
  }

  @Test
  void shouldConnectToHubWithTheStubAuthenticator() {
    // when - then
    contextRunner
        .withPropertyValues("camunda.hub.base-url=https://hub.example.com")
        .run(
            context -> {
              assertThat(context).hasSingleBean(FanoutFactory.class);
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
        .withPropertyValues("camunda.hub.base-url=https://hub.example.com")
        .withBean(RequestAuthenticator.class, () -> authenticator)
        .run(
            context -> {
              assertThat(context).hasSingleBean(FanoutFactory.class);
              assertThat(
                      HubFanoutConfiguration.requestAuthenticator(
                          context.getBeanProvider(RequestAuthenticator.class)))
                  .isSameAs(authenticator);
            });
  }

  private static Camunda camundaWithBaseUrl() {
    final var camunda = new Camunda();
    camunda.getHub().setBaseUrl("https://hub.example.com");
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
