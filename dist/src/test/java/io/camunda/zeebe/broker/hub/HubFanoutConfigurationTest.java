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
import io.camunda.zeebe.engine.api.FanoutFactories;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

final class HubFanoutConfigurationTest {

  private static final String BASE_URL = "https://hub.example.com";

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
              assertThat(context).doesNotHaveBean(FanoutFactory.class);
              assertThat(context).doesNotHaveBean(RequestAuthenticator.class);
            });
  }

  @Test
  void shouldConnectNoHubWithABlankBaseUrl() {
    // when - then
    withBaseUrl(" ").run(context -> assertThat(context).doesNotHaveBean(FanoutFactory.class));
  }

  @Test
  void shouldConnectToHubWithAnApostropheInTheBaseUrl() {
    // when - then
    withBaseUrl("https://hub.example.com/o'brien")
        .run(context -> assertThat(context).hasSingleBean(FanoutFactory.class));
  }

  @Test
  void shouldTreatTheBaseUrlAsDataNotAsAnExpression() {
    // given - would turn the condition false if the value were evaluated as SpEL
    final var baseUrl = "https://hub.example.com/'.isEmpty()&&'x";

    // when - then
    withBaseUrl(baseUrl).run(context -> assertThat(context).hasSingleBean(FanoutFactory.class));
  }

  @Test
  void shouldConnectToHubWithTheStubAuthenticator() {
    // when - then
    withBaseUrl(BASE_URL)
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
    withBaseUrl(BASE_URL)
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

  @Test
  void shouldHandEveryTenantTheNotConnectedFactoryWithoutABaseUrl() {
    // when - then
    contextRunner
        .withBean(Camunda.class, () -> camundaWithBaseUrl(null))
        .run(
            context ->
                assertThat(
                        HubFanoutConfiguration.fanoutFactory(
                            context.getBeanProvider(FanoutFactory.class)))
                    .isSameAs(FanoutFactories.NOT_CONNECTED));
  }

  @Test
  void shouldHandEveryTenantTheFactoryOfTheBaseUrl() {
    // when - then
    withBaseUrl(BASE_URL)
        .run(
            context ->
                assertThat(
                        HubFanoutConfiguration.fanoutFactory(
                            context.getBeanProvider(FanoutFactory.class)))
                    .isSameAs(context.getBean(FanoutFactory.class)));
  }

  /** The condition reads the property and the bean reads the unified configuration: set both. */
  private ApplicationContextRunner withBaseUrl(final String baseUrl) {
    return contextRunner
        .withPropertyValues("camunda.hub.base-url=" + baseUrl)
        .withBean(Camunda.class, () -> camundaWithBaseUrl(baseUrl));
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
