/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.pt;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.cluster.PhysicalTenantLifecycleRegistry;
import io.camunda.cluster.PhysicalTenantLifecycleState;
import io.camunda.cluster.PhysicalTenantLifecycleStatus;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.gateway.health.Status;
import io.camunda.zeebe.gateway.impl.SpringGatewayBridge;
import java.time.Instant;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

@NullMarked
@Configuration(proxyBeanMethods = false)
public class PhysicalTenantLifecycleConfiguration {

  private volatile PhysicalTenantLifecycleStatus nodeLifecycle =
      new PhysicalTenantLifecycleStatus(PhysicalTenantLifecycleState.STARTING, Instant.now(), null);

  /**
   * Fixed tenants finish local startup with the application. RUNNING does not imply UP: the health
   * indicator checks command and storage readiness separately for each tenant.
   */
  @EventListener
  void onApplicationReady(final ApplicationReadyEvent event) {
    nodeLifecycle =
        new PhysicalTenantLifecycleStatus(
            PhysicalTenantLifecycleState.RUNNING, Instant.ofEpochMilli(event.getTimestamp()), null);
  }

  @Bean
  PhysicalTenantLifecycleRegistry physicalTenantLifecycleRegistry(
      final PhysicalTenantIds tenantIds) {
    return () -> {
      final var status = nodeLifecycle;
      return tenantIds.known().stream()
          .collect(Collectors.toUnmodifiableMap(Function.identity(), id -> status));
    };
  }

  @Bean
  PhysicalTenantLifecycleHealthIndicator physicalTenantsHealthIndicator(
      final PhysicalTenantLifecycleRegistry registry,
      final ObjectProvider<BrokerTopologyManager> topologyManager,
      final ObjectProvider<SpringBrokerBridge> brokerBridge,
      final ObjectProvider<SpringGatewayBridge> gatewayBridge,
      final SecondaryStorageReadiness storageReadiness) {
    return new PhysicalTenantLifecycleHealthIndicator(
        registry,
        () ->
            isNodeCommandPathStarted(brokerBridge.getIfAvailable(), gatewayBridge.getIfAvailable())
                ? topologyManager.getIfAvailable()
                : null,
        storageReadiness);
  }

  // Broker readiness includes all tenants. Check only node startup here so one tenant's
  // unavailable partitions cannot make another tenant report DOWN. A refused broker counts as
  // started for its startup probe, but runs none of the partitions, so it does not count here.
  private static boolean isNodeCommandPathStarted(
      final @Nullable SpringBrokerBridge broker, final @Nullable SpringGatewayBridge gateway) {
    if (broker != null) {
      return broker
          .getBrokerHealthCheckService()
          .filter(service -> service.isBrokerStarted() && !service.isRefused())
          .isPresent();
    }
    return gateway != null && gateway.getGatewayStatus().orElse(Status.INITIAL) == Status.RUNNING;
  }
}
