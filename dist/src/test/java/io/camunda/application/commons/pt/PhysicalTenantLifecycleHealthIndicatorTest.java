/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.pt;

import static io.camunda.application.commons.pt.PhysicalTenantSchemaInitializationHealthIndicator.DEGRADED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.FAILED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.REMOVED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.RESTARTING;
import static io.camunda.cluster.PhysicalTenantLifecycleState.RESTART_FAILED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.STARTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.cluster.PhysicalTenantLifecycleState;
import io.camunda.cluster.PhysicalTenantLifecycleStatus;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

class PhysicalTenantLifecycleHealthIndicatorTest {

  private static final Instant NOW = Instant.parse("2026-03-01T00:00:00Z");

  private final Map<String, PhysicalTenantLifecycleStatus> statuses = new HashMap<>();
  private final BrokerTopologyManager manager = mock(BrokerTopologyManager.class);
  private final PhysicalTenantLifecycleHealthIndicator indicator =
      new PhysicalTenantLifecycleHealthIndicator(
          () -> statuses, () -> manager, SecondaryStorageReadiness.ALWAYS_READY);

  @Test
  void shouldExposeAllTenantStatesAndTheirHealth() {
    // given
    report("a", STARTING, null);
    report("b", PhysicalTenantLifecycleState.RUNNING, null);
    report("c", RESTARTING, null);
    report("d", RESTART_FAILED, "reload failed");
    report("e", PhysicalTenantLifecycleState.RUNNING, null);
    final var healthy = topologyWithHealthyLeader();
    when(manager.getTopology("b")).thenReturn(healthy);
    final var missingLeader = mock(BrokerClusterState.class);
    when(missingLeader.getBrokers()).thenReturn(List.of(BrokerMemberId.from(0)));
    when(missingLeader.getPartitions()).thenReturn(List.of(1));
    when(manager.getTopology("e")).thenReturn(missingLeader);
    report("f", FAILED, "startup failed");
    report("g", REMOVED, null);

    // when
    final var health = indicator.health();

    // then
    assertThat(health.getStatus()).isEqualTo(DEGRADED);
    assertThat(health.getDetails())
        .containsOnlyKeys("a", "b", "c", "d", "e", "f", "g")
        .containsEntry("a", details("STARTING", "DEGRADED"))
        .containsEntry("b", details("RUNNING", "UP"))
        .containsEntry("c", details("RESTARTING", "DEGRADED"))
        .containsEntry("d", details("RESTART_FAILED", "DOWN", "reload failed"))
        .containsEntry("e", details("RUNNING", "DEGRADED"))
        .containsEntry("f", details("FAILED", "DOWN", "startup failed"))
        .containsEntry("g", details("REMOVED", "DEGRADED"));
  }

  @Test
  void shouldOnlyReportDownWhenEveryActiveTenantFailed() {
    // given
    report("b", STARTING, null);
    report("c", REMOVED, null);
    report("a", FAILED, "startup failed");
    assertThat(indicator.health().getStatus()).isEqualTo(DEGRADED);

    // when
    report("b", RESTARTING, null);
    assertThat(indicator.health().getStatus()).isEqualTo(DEGRADED);
    report("b", RESTART_FAILED, "reload failed");

    // then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void shouldNotCountRemovedTenantsInRollup() {
    // given
    report("a", PhysicalTenantLifecycleState.RUNNING, null);
    report("b", REMOVED, null);
    final var healthy = topologyWithHealthyLeader();
    when(manager.getTopology("a")).thenReturn(healthy);

    // when/then
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    report("a", REMOVED, null);
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void shouldSanitizeAndTruncateErrors() {
    // given
    report("a", FAILED, "failure\n" + "x".repeat(300));

    // when
    final var details = (Map<?, ?>) indicator.health().getDetails().get("a");

    // then
    assertThat((String) details.get("error"))
        .hasSize(256)
        .startsWith("failure x")
        .endsWith("... (see logs)")
        .doesNotContain("\n");
  }

  private static BrokerClusterState topologyWithHealthyLeader() {
    final var topology = mock(BrokerClusterState.class);
    final var leader = BrokerMemberId.from(0);
    when(topology.getBrokers()).thenReturn(List.of(leader));
    when(topology.getPartitions()).thenReturn(List.of(1));
    when(topology.getLeaderForPartition(1)).thenReturn(leader);
    when(topology.getPartitionHealth(leader, 1)).thenReturn(PartitionHealthStatus.HEALTHY);
    return topology;
  }

  private void report(
      final String tenantId, final PhysicalTenantLifecycleState state, final String error) {
    statuses.put(tenantId, new PhysicalTenantLifecycleStatus(state, NOW, error));
  }

  private static Map<String, String> details(final String state, final String status) {
    return Map.of("state", state, "status", status, "since", NOW.toString());
  }

  private static Map<String, String> details(
      final String state, final String status, final String error) {
    return Map.of("state", state, "status", status, "since", NOW.toString(), "error", error);
  }
}
