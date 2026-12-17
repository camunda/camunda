/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.pt;

import static io.camunda.cluster.PhysicalTenantLifecycleState.FAILED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.REMOVED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.RUNNING;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PhysicalTenantLifecycleHealthIndicatorTest {

  private static final Instant SINCE = Instant.parse("2026-03-01T00:00:00Z");
  private final Map<String, PhysicalTenantLifecycleStatus> statuses = new HashMap<>();
  private final BrokerTopologyManager manager = mock(BrokerTopologyManager.class);
  private final SecondaryStorageReadiness storage = mock(SecondaryStorageReadiness.class);
  private final PhysicalTenantLifecycleHealthIndicator indicator =
      new PhysicalTenantLifecycleHealthIndicator(() -> statuses, () -> manager, storage);

  @ParameterizedTest
  @CsvSource({
    "STARTING, DEGRADED",
    "RESTARTING, DEGRADED",
    "RESTART_FAILED, DOWN",
    "FAILED, DOWN",
    "REMOVED, DEGRADED"
  })
  void shouldReportNonRunningTenantHealth(
      final PhysicalTenantLifecycleState state, final String expected) {
    // given
    statuses.put("a", new PhysicalTenantLifecycleStatus(state, SINCE, null));

    // when/then
    assertThat(indicator.health().getDetails())
        .containsEntry(
            "a", Map.of("state", state.name(), "status", expected, "since", SINCE.toString()));
  }

  @ParameterizedTest
  @CsvSource({
    "HEALTHY, true, UP",
    "HEALTHY, false, DEGRADED",
    "UNHEALTHY, true, DOWN",
    "NULL_VAL, true, DEGRADED"
  })
  void shouldDeriveRunningTenantHealthFromLeaderAndStorage(
      final PartitionHealthStatus leaderHealth, final boolean ready, final String expected) {
    // given
    runningTenant("a", leaderHealth, ready);

    // when/then
    assertThat(indicator.health().getDetails())
        .containsEntry(
            "a", Map.of("state", "RUNNING", "status", expected, "since", SINCE.toString()));
  }

  @Test
  void shouldAggregateOnlyActiveTenants() {
    // given
    statuses.put("removed", new PhysicalTenantLifecycleStatus(REMOVED, SINCE, null));
    runningTenant("a", PartitionHealthStatus.HEALTHY, true);
    assertThat(indicator.health().getStatus().getCode()).isEqualTo("UP");

    // when/then
    statuses.put("b", new PhysicalTenantLifecycleStatus(FAILED, SINCE, null));
    assertThat(indicator.health().getStatus().getCode()).isEqualTo("DEGRADED");
    statuses.put("a", new PhysicalTenantLifecycleStatus(FAILED, SINCE, null));
    assertThat(indicator.health().getStatus().getCode()).isEqualTo("DOWN");
  }

  @Test
  void shouldSanitizeAndTruncateErrors() {
    // given
    statuses.put(
        "a", new PhysicalTenantLifecycleStatus(FAILED, SINCE, "failure\n" + "x".repeat(300)));

    // when
    final var details = (Map<?, ?>) indicator.health().getDetails().get("a");

    // then
    assertThat((String) details.get("error"))
        .hasSize(256)
        .startsWith("failure x")
        .endsWith("... (see logs)");
  }

  private void runningTenant(
      final String id, final PartitionHealthStatus health, final boolean ready) {
    statuses.put(id, new PhysicalTenantLifecycleStatus(RUNNING, SINCE, null));
    final var topology = mock(BrokerClusterState.class);
    final var leader = BrokerMemberId.from(0);
    when(manager.getTopology(id)).thenReturn(topology);
    when(topology.getBrokers()).thenReturn(List.of(leader));
    when(topology.getPartitions()).thenReturn(List.of(1));
    when(topology.getLeaderForPartition(1)).thenReturn(leader);
    when(topology.getPartitionHealth(leader, 1)).thenReturn(health);
    when(storage.isReady(id)).thenReturn(ready);
  }
}
