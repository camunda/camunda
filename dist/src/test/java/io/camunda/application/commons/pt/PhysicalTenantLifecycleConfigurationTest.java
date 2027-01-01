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
import io.camunda.cluster.PhysicalTenantLifecycleStatus;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.gateway.health.Status;
import io.camunda.zeebe.gateway.impl.SpringGatewayBridge;
import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;

class PhysicalTenantLifecycleConfigurationTest {

  private final PhysicalTenantLifecycleConfiguration configuration =
      new PhysicalTenantLifecycleConfiguration();

  @Test
  void shouldTransitionFixedTenantsToRunningWhenTheApplicationIsReady() {
    // given
    final var registry = configuration.physicalTenantLifecycleRegistry(() -> Set.of("a", "b"));
    final var ready = mock(ApplicationReadyEvent.class);
    when(ready.getTimestamp()).thenReturn(1234L);
    assertThat(registry.statuses())
        .containsOnlyKeys("a", "b")
        .allSatisfy((id, status) -> assertThat(status.state()).isEqualTo(STARTING));

    // when
    configuration.onApplicationReady(ready);

    // then
    final var running =
        new PhysicalTenantLifecycleStatus(RUNNING, Instant.ofEpochMilli(1234L), null);
    assertThat(registry.statuses()).isEqualTo(Map.of("a", running, "b", running));
  }

  @ParameterizedTest
  @ValueSource(strings = {"broker", "gateway"})
  void shouldRequireAStartedCommandPathEvenWithAHealthyLeader(final String role) {
    // given
    final var beans = new DefaultListableBeanFactory();
    final var broker = new SpringBrokerBridge();
    final var gateway = new SpringGatewayBridge();
    final var service = mock(BrokerHealthCheckService.class);
    broker.registerBrokerHealthCheckServiceSupplier(() -> service);
    beans.registerSingleton(role, "broker".equals(role) ? broker : gateway);
    final var indicator = indicatorWithAHealthyLeader(beans);
    assertThat(indicator.health().getStatus().getCode()).isEqualTo("DOWN");

    // when
    when(service.isBrokerStarted()).thenReturn(true);
    gateway.registerGatewayStatusSupplier(() -> Status.RUNNING);

    // then
    assertThat(indicator.health().getStatus().getCode()).isEqualTo("UP");
  }

  @Test
  void shouldReportTheTenantsDownOnARefusedBrokerEvenWithAHealthyLeader() {
    // given - a refused broker counts as started, but runs none of the partitions
    final var beans = new DefaultListableBeanFactory();
    final var broker = new SpringBrokerBridge();
    final var service = mock(BrokerHealthCheckService.class);
    when(service.isBrokerStarted()).thenReturn(true);
    when(service.isRefused()).thenReturn(true);
    broker.registerBrokerHealthCheckServiceSupplier(() -> service);
    beans.registerSingleton("broker", broker);
    final var indicator = indicatorWithAHealthyLeader(beans);

    // when
    final var health = indicator.health();

    // then
    assertThat(health.getStatus().getCode()).isEqualTo("DOWN");
  }

  private PhysicalTenantLifecycleHealthIndicator indicatorWithAHealthyLeader(
      final DefaultListableBeanFactory beans) {
    final var manager = mock(BrokerTopologyManager.class);
    final var topology = mock(BrokerClusterState.class);
    final var leader = BrokerMemberId.from(0);
    when(manager.getTopology("a")).thenReturn(topology);
    when(topology.getBrokers()).thenReturn(List.of(leader));
    when(topology.getPartitions()).thenReturn(List.of(1));
    when(topology.getLeaderForPartition(1)).thenReturn(leader);
    when(topology.getPartitionHealth(leader, 1)).thenReturn(PartitionHealthStatus.HEALTHY);
    beans.registerSingleton("manager", manager);
    configuration.onApplicationReady(mock(ApplicationReadyEvent.class));
    return configuration.physicalTenantsHealthIndicator(
        configuration.physicalTenantLifecycleRegistry(() -> Set.of("a")),
        beans.getBeanProvider(BrokerTopologyManager.class),
        beans.getBeanProvider(SpringBrokerBridge.class),
        beans.getBeanProvider(SpringGatewayBridge.class),
        SecondaryStorageReadiness.ALWAYS_READY);
  }
}
