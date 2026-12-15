/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.metrics;

import static io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc.REQUESTS_QUEUED_CURRENT;
import static io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc.RequestsQueuedKeyNames.TYPE;

import io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc.GatewayKeyNames;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc.GatewayProtocol;
import io.camunda.zeebe.util.micrometer.BoundedMeterCache;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.camunda.zeebe.util.micrometer.StatefulGauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;

/**
 * Records the number of long polling requests blocked per job type, for one physical tenant. Every
 * instance is tagged with its physical tenant; use {@link LongPollingMetricsFactory} to obtain one
 * rather than constructing it directly.
 */
public sealed class LongPollingMetrics {

  private final BoundedMeterCache<StatefulGauge> requestsQueued;

  LongPollingMetrics(
      final MeterRegistry registry,
      final GatewayProtocol gatewayProtocol,
      final String physicalTenantId) {
    final var provider =
        StatefulGauge.builder(REQUESTS_QUEUED_CURRENT.getName())
            .description(REQUESTS_QUEUED_CURRENT.getDescription())
            .tag(GatewayKeyNames.GATEWAY_PROTOCOL.asString(), gatewayProtocol.value())
            .tag(
                PartitionKeyNames.PHYSICAL_TENANT.asString(),
                Objects.requireNonNull(
                    physicalTenantId, PartitionKeyNames.PHYSICAL_TENANT.asString()))
            .withRegistry(registry);

    requestsQueued = BoundedMeterCache.of(registry, provider, TYPE);
  }

  protected LongPollingMetrics(final BoundedMeterCache<StatefulGauge> requestsQueued) {
    this.requestsQueued = requestsQueued;
  }

  /**
   * Returns an instance of {@link LongPollingMetrics} which does nothing. Mostly useful for
   * testing.
   */
  public static LongPollingMetrics noop() {
    return new Noop();
  }

  /** Sets the number of long polling requests which are idle for a given job type */
  public void setBlockedRequestsCount(final String type, final int count) {
    requestsQueued.get(type).set(count);
  }

  /**
   * Adjusts the number of long polling requests which are idle for a given job type by {@code
   * delta}. Safe for concurrent updates from a shared fallback handler and a dedicated tenant
   * handler targeting the same physical tenant.
   */
  public void updateBlockedRequestsCount(final String type, final int delta) {
    if (delta == 0) {
      return;
    }
    final var gauge = requestsQueued.get(type);
    if (delta > 0) {
      for (int i = 0; i < delta; i++) {
        gauge.increment();
      }
    } else {
      for (int i = 0; i < -delta; i++) {
        if (gauge.value() > 0) {
          gauge.decrement();
        }
      }
    }
  }

  private static final class Noop extends LongPollingMetrics {

    private Noop() {
      super(null);
    }

    @Override
    public void setBlockedRequestsCount(final String type, final int count) {}

    @Override
    public void updateBlockedRequestsCount(final String type, final int delta) {}
  }
}
