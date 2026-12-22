/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

final class BrokerLiveHealthIndicatorTest {

  private final SpringBrokerBridge brokerBridge = mock(SpringBrokerBridge.class);
  private final BrokerHealthCheckService healthCheckService = mock(BrokerHealthCheckService.class);
  private final BrokerLiveHealthIndicator indicator = new BrokerLiveHealthIndicator(brokerBridge);

  @BeforeEach
  void setUp() {
    when(brokerBridge.getBrokerHealthCheckService()).thenReturn(Optional.of(healthCheckService));
  }

  @Test
  void shouldBeUpWhenTheBrokerIsReady() {
    // given
    when(healthCheckService.isBrokerReady()).thenReturn(true);

    // when
    final var health = indicator.health();

    // then
    assertThat(health.getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldBeUpWhenTheBrokerIsRefused() {
    // given - a refused broker is never ready
    when(healthCheckService.isRefused()).thenReturn(true);
    when(healthCheckService.isBrokerReady()).thenReturn(false);

    // when
    final var health = indicator.health();

    // then
    assertThat(health.getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldBeDownWhenTheBrokerIsNeitherReadyNorRefused() {
    // given
    when(healthCheckService.isRefused()).thenReturn(false);
    when(healthCheckService.isBrokerReady()).thenReturn(false);

    // when
    final var health = indicator.health();

    // then
    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void shouldBeDownWithoutAHealthCheckService() {
    // given
    when(brokerBridge.getBrokerHealthCheckService()).thenReturn(Optional.empty());

    // when
    final var health = indicator.health();

    // then
    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
  }
}
