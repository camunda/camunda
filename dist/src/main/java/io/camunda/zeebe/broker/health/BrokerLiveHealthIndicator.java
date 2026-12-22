/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.health;

import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Reports whether the broker is live, for the liveness probe. The broker is live once it is ready,
 * so that a broker that never becomes ready is restarted.
 *
 * <p>A broker that was refused because its binary misses a capability that the cluster has enabled
 * is live as well. It never becomes ready, and a restart with the same binary would refuse it
 * again, so restarting it only hides the reason in a restart loop.
 */
@NullMarked
@Component
public final class BrokerLiveHealthIndicator implements HealthIndicator {
  private static final Health LIVE = Health.up().build();
  private static final Health NOT_LIVE = Health.down().build();

  private final SpringBrokerBridge brokerBridge;

  @Autowired
  public BrokerLiveHealthIndicator(final SpringBrokerBridge brokerBridge) {
    this.brokerBridge = brokerBridge;
  }

  @Override
  public Health health() {
    final var isLive =
        brokerBridge
            .getBrokerHealthCheckService()
            .map(BrokerLiveHealthIndicator::isLive)
            .orElse(false);
    return isLive ? LIVE : NOT_LIVE;
  }

  private static boolean isLive(final BrokerHealthCheckService healthCheckService) {
    return healthCheckService.isRefused() || healthCheckService.isBrokerReady();
  }
}
