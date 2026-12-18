/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.pt;

import static io.camunda.application.commons.pt.PhysicalTenantSchemaInitializationHealthIndicator.DEGRADED;
import static io.camunda.cluster.PhysicalTenantLifecycleState.REMOVED;

import io.camunda.cluster.PhysicalTenantLifecycleRegistry;
import io.camunda.cluster.PhysicalTenantLifecycleState;
import io.camunda.cluster.PhysicalTenantLifecycleStatus;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.PartitionGroupHealth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

/** Per-tenant lifecycle information for general health only, not for node probes. */
@NullMarked
public final class PhysicalTenantLifecycleHealthIndicator implements HealthIndicator {

  private final PhysicalTenantLifecycleRegistry registry;

  private final Supplier<@Nullable BrokerTopologyManager> startedTopologyManager;
  private final SecondaryStorageReadiness storageReadiness;

  PhysicalTenantLifecycleHealthIndicator(
      final PhysicalTenantLifecycleRegistry registry,
      final Supplier<@Nullable BrokerTopologyManager> startedTopologyManager,
      final SecondaryStorageReadiness storageReadiness) {
    this.registry = registry;
    this.startedTopologyManager = startedTopologyManager;
    this.storageReadiness = storageReadiness;
  }

  @Override
  public Health health() {
    final var manager = startedTopologyManager.get();
    final var details = new LinkedHashMap<String, Object>();
    var active = 0;
    var healthy = 0;
    var failed = 0;
    for (final var tenant : registry.statuses().entrySet()) {
      final var status = tenant.getValue();
      final var id = tenant.getKey();
      final var health = healthOf(id, status.state(), manager);
      details.put(id, detailsOf(status, health));
      if (status.state() != REMOVED) {
        active++;
        if (Status.UP.equals(health)) {
          healthy++;
        } else if (Status.DOWN.equals(health)) {
          failed++;
        }
      }
    }
    final var overall = healthy == active ? Status.UP : failed == active ? Status.DOWN : DEGRADED;
    return Health.status(overall).withDetails(details).build();
  }

  private Status healthOf(
      final String id,
      final PhysicalTenantLifecycleState state,
      final @Nullable BrokerTopologyManager manager) {
    return switch (state) {
      case FAILED, RESTART_FAILED -> Status.DOWN;
      case STARTING, RESTARTING, REMOVED -> DEGRADED;
      case RUNNING -> {
        if (manager == null) {
          yield Status.DOWN;
        }
        yield switch (PartitionGroupHealth.of(manager.getTopology(id)).status()) {
          case DOWN -> Status.DOWN;
          case DEGRADED -> DEGRADED;
          case UP -> storageReadiness.isReady(id) ? Status.UP : DEGRADED;
        };
      }
    };
  }

  private static Map<String, Object> detailsOf(
      final PhysicalTenantLifecycleStatus lifecycle, final Status health) {
    final var details = new LinkedHashMap<String, Object>();
    details.put("state", lifecycle.state().name());
    details.put("status", health.getCode());
    details.put("since", lifecycle.since().toString());
    final var error =
        switch (lifecycle.state()) {
          case FAILED, RESTART_FAILED -> lifecycle.error();
          default -> null;
        };
    if (error != null) {
      details.put(
          "error",
          PhysicalTenantSchemaInitializationHealthIndicator.truncate(
              error.replaceAll("\\p{Cntrl}", " ")));
    }
    return details;
  }
}
