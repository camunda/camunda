/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.engine.api.EngineFactory;
import io.camunda.zeebe.engine.api.HubFanout;
import io.camunda.zeebe.util.FeatureFlags;
import org.jspecify.annotations.Nullable;

/**
 * Bundles all per-physical-tenant objects required to bootstrap the services for a given physical
 * tenant.
 *
 * <p>BrokerCfg present here contains the full effective configuration to be applied to the physical
 * tenant.
 *
 * <p>exporterRepository contains all exporters that are configured for the physical tenant with the
 * corresponding configuration.
 *
 * <p>secretStoreRegistry holds the tenant's configured secret stores and their caches, read on job
 * activation to inject resolved secrets.
 *
 * <p>engineFactory is the engine implementation the tenant's partitions run, provided by the
 * application so that the broker never depends on the engine itself.
 *
 * <p>{@code cpuShare} is the resolved CPU quota per partition replica: the tenant override, or the
 * root share if configured. There is no implicit default. The loader requires a resolved share when
 * CPU accounting is enabled.
 *
 * <p>hubFanoutFactory is the fan-out client that reads the feed of Hub, shared by every physical
 * tenant; {@link HubFanout#NOT_CONNECTED} if the cluster is not connected to Hub. Only a
 * hub-managed tenant reads it.
 */
public record PhysicalTenantContext(
    EngineSecurityConfig securityConfig,
    BrokerRequestAuthorizationConverter authorizationConverter,
    FeatureFlags featureFlags,
    BrokerCfg config,
    ExporterRepository exporterRepository,
    SecretStoreRegistry secretStoreRegistry,
    EngineFactory engineFactory,
    @Nullable Double cpuShare,
    FanoutFactory hubFanoutFactory) {

  /** A physical tenant of a cluster that is not connected to Hub. */
  public PhysicalTenantContext(
      final EngineSecurityConfig securityConfig,
      final BrokerRequestAuthorizationConverter authorizationConverter,
      final FeatureFlags featureFlags,
      final BrokerCfg config,
      final ExporterRepository exporterRepository,
      final SecretStoreRegistry secretStoreRegistry,
      final EngineFactory engineFactory,
      final @Nullable Double cpuShare) {
    this(
        securityConfig,
        authorizationConverter,
        featureFlags,
        config,
        exporterRepository,
        secretStoreRegistry,
        engineFactory,
        cpuShare,
        HubFanout.NOT_CONNECTED);
  }
}
