/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.pt;

import static io.camunda.cluster.PhysicalTenantLifecycleState.RUNNING;
import static io.camunda.cluster.PhysicalTenantLifecycleState.STARTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.cluster.PhysicalTenantLifecycleRegistry;
import io.camunda.cluster.PhysicalTenantLifecycleState;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.gateway.health.Status;
import io.camunda.zeebe.gateway.impl.SpringGatewayBridge;
import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PhysicalTenantLifecycleConfigurationTest {

  private static final String TENANT = "test-tenant";
  private static final BrokerMemberId LEADER = BrokerMemberId.from(0);
  private final BrokerClusterState topology = mock(BrokerClusterState.class);
  private final BrokerTopologyManager manager = mock(BrokerTopologyManager.class);

  private ApplicationContextRunner baseRunner() {
    when(manager.getTopology(TENANT)).thenReturn(topology);
    when(topology.getBrokers()).thenReturn(List.of(LEADER));
    when(topology.getPartitions()).thenReturn(List.of(1));
    return new ApplicationContextRunner()
        .withUserConfiguration(
            PhysicalTenantLifecycleConfiguration.class, UnifiedConfiguration.class)
        .withBean(PhysicalTenantIds.class, () -> () -> Set.of(TENANT))
        .withBean(BrokerTopologyManager.class, () -> manager);
  }

  @Test
  void shouldRequireBrokerStartupAndAHealthyLeaderWithoutSecondaryStorage() {
    // given
    final var service = mock(BrokerHealthCheckService.class);
    final var bridge = new SpringBrokerBridge();
    bridge.registerBrokerHealthCheckServiceSupplier(() -> service);

    baseRunner()
        .withUserConfiguration(SecondaryStorageReadinessConfiguration.class)
        .withPropertyValues("camunda.data.secondary-storage.type=none")
        .withBean(SpringBrokerBridge.class, () -> bridge)
        .run(
            context -> {
              final var registry = context.getBean(PhysicalTenantLifecycleRegistry.class);
              final var indicator = context.getBean(PhysicalTenantLifecycleHealthIndicator.class);
              advertiseHealthyLeader();
              assertThat(state(registry)).isEqualTo(STARTING);

              // when
              context.publishEvent(
                  new ApplicationReadyEvent(
                      new SpringApplication(), new String[0], context, Duration.ZERO));

              // then
              assertThat(state(registry)).isEqualTo(RUNNING);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("DOWN");
              when(service.isBrokerStarted()).thenReturn(true);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("UP");
            });
  }

  @Test
  void shouldKeepRunningWhileStorageReadinessChanges() {
    // given
    final var bridge = new SpringGatewayBridge();
    final var storage = mock(SecondaryStorageReadiness.class);
    baseRunner()
        .withBean(SpringGatewayBridge.class, () -> bridge)
        .withBean(SecondaryStorageReadiness.class, () -> storage)
        .run(
            context -> {
              final var registry = context.getBean(PhysicalTenantLifecycleRegistry.class);
              assertThat(state(registry)).isEqualTo(STARTING);

              // when
              context.publishEvent(
                  new ApplicationReadyEvent(
                      new SpringApplication(), new String[0], context, Duration.ZERO));

              // then
              final var running = registry.statuses().get(TENANT);
              assertThat(running.state()).isEqualTo(RUNNING);
              advertiseHealthyLeader();
              final var indicator = context.getBean(PhysicalTenantLifecycleHealthIndicator.class);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("DOWN");
              bridge.registerGatewayStatusSupplier(() -> Status.RUNNING);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("DEGRADED");
              when(storage.isReady(TENANT)).thenReturn(true);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("UP");
              assertThat(registry.statuses().get(TENANT)).isEqualTo(running);
            });
  }

  @Test
  void shouldKeepRunningWhileLeaderHealthChanges() {
    // given
    final var bridge = new SpringGatewayBridge();
    bridge.registerGatewayStatusSupplier(() -> Status.RUNNING);
    baseRunner()
        .withBean(SpringGatewayBridge.class, () -> bridge)
        .withBean(SecondaryStorageReadiness.class, () -> SecondaryStorageReadiness.ALWAYS_READY)
        .run(
            context -> {
              when(topology.getPartitions()).thenReturn(List.of(1, 2));
              final var registry = context.getBean(PhysicalTenantLifecycleRegistry.class);
              assertThat(state(registry)).isEqualTo(STARTING);

              // when
              context.publishEvent(
                  new ApplicationReadyEvent(
                      new SpringApplication(), new String[0], context, Duration.ZERO));

              // then
              final var running = registry.statuses().get(TENANT);
              assertThat(running.state()).isEqualTo(RUNNING);
              advertiseHealthyLeader();
              final var indicator = context.getBean(PhysicalTenantLifecycleHealthIndicator.class);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("DEGRADED");
              when(topology.getLeaderForPartition(2)).thenReturn(LEADER);
              when(topology.getPartitionHealth(LEADER, 2)).thenReturn(PartitionHealthStatus.DEAD);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("DEGRADED");
              when(topology.getPartitionHealth(LEADER, 1))
                  .thenReturn(PartitionHealthStatus.UNHEALTHY);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("DOWN");
              assertThat(registry.statuses().get(TENANT)).isEqualTo(running);
              advertiseHealthyLeader();
              when(topology.getPartitionHealth(LEADER, 2))
                  .thenReturn(PartitionHealthStatus.HEALTHY);
              assertThat(indicator.health().getStatus().getCode()).isEqualTo("UP");
              assertThat(registry.statuses().get(TENANT)).isEqualTo(running);
            });
  }

  private void advertiseHealthyLeader() {
    when(topology.getLeaderForPartition(1)).thenReturn(LEADER);
    when(topology.getPartitionHealth(LEADER, 1)).thenReturn(PartitionHealthStatus.HEALTHY);
  }

  private static PhysicalTenantLifecycleState state(
      final PhysicalTenantLifecycleRegistry registry) {
    return registry.statuses().get(TENANT).state();
  }
}
