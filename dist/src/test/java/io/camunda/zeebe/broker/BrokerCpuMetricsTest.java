/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.partitioning.BrokerCpuMetricsDoc;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class BrokerCpuMetricsTest {
  @Test
  void shouldExposeBrokerGaugesWithoutTenantLabels() {
    final var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    try (final var accounting =
        new PhysicalTenantCpuAccounting(
            MemberId.from("0"),
            Map.of(),
            CurrentClusterConfiguration.init(),
            mock(PhysicalTenantActorSchedulers.class),
            Duration.ofMillis(100),
            0.25,
            registry)) {
      accounting.start();
      final double capacity = registry.get(BrokerCpuMetricsDoc.CAPACITY.getName()).gauge().value();
      assertThat(capacity).isPositive();
      assertThat(registry.get(BrokerCpuMetricsDoc.USABLE.getName()).gauge().value())
          .isCloseTo(capacity * 0.75, within(1e-9));
      assertThat(registry.scrape())
          .contains(
              "camunda_cpu_budget_broker_capacity_cpus ",
              "camunda_cpu_budget_broker_usable_cpus ",
              "camunda_cpu_budget_broker_allocated_cpus 0",
              "camunda_cpu_budget_broker_overcommitted 0");
    } finally {
      registry.close();
    }
  }
}
