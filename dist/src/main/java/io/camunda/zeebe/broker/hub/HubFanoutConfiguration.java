/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.hub;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.fanout.client.FanoutConfig;
import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.http.HttpFanoutFactory;
import io.camunda.fanout.client.port.RequestAuthenticator;
import io.camunda.fanout.protocol.FanoutProtocol;
import io.camunda.zeebe.engine.api.HubFanout;
import java.net.URI;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Builds the fan-out factory that reads the feed of Hub once {@code camunda.hub.base-url} is set;
 * without it, the factory is {@link HubFanout#NOT_CONNECTED}. It is built here, not in the broker,
 * as its request authenticator is configured outside the broker. One factory serves every physical
 * tenant; a hub-managed one reads the feed of its configured Hub target.
 */
@NullMarked
@Configuration(proxyBeanMethods = false)
public class HubFanoutConfiguration {

  @Bean
  public FanoutFactory hubFanoutFactory(
      final UnifiedConfiguration unifiedConfiguration,
      final ObjectProvider<RequestAuthenticator> requestAuthenticators) {
    final var hub = unifiedConfiguration.getCamunda().getHub();
    final var baseUrl = hub.getBaseUrl();
    if (baseUrl == null || baseUrl.isBlank()) {
      return HubFanout.NOT_CONNECTED;
    }
    final var config =
        new FanoutConfig(
            URI.create(baseUrl),
            hub.getFanout().getPollWait(),
            hub.getFanout().getBackoff(),
            Set.of(FanoutProtocol.POLICY_CHANGE_SET_V1, FanoutProtocol.MANAGEMENT_STATUS_V1));
    return HttpFanoutFactory.create(config, requestAuthenticator(requestAuthenticators));
  }

  /**
   * The request authenticator bean, if there is one. Until the Camunda security library provides
   * it, the requests go without credentials.
   */
  static RequestAuthenticator requestAuthenticator(
      final ObjectProvider<RequestAuthenticator> requestAuthenticators) {
    return requestAuthenticators.getIfAvailable(UnauthenticatedHubRequests::new);
  }
}
