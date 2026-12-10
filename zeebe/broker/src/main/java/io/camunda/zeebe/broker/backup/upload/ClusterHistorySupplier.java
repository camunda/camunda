/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.broker.partitioning.topology.ClusterConfigurationService;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Derives a physical tenant's active backup history from the broker's cluster configuration. */
public final class ClusterHistorySupplier {

  private ClusterHistorySupplier() {}

  /**
   * Returns the active history of {@code tenantId}, which is empty until the cluster configuration
   * service is set and its current configuration has a cluster ID.
   */
  public static HistorySupplier of(
      final Supplier<@Nullable ClusterConfigurationService> configurationService,
      final String tenantId) {
    return new DeterministicHistorySupplier(() -> clusterId(configurationService.get()), tenantId);
  }

  private static Optional<String> clusterId(
      final @Nullable ClusterConfigurationService configurationService) {
    if (configurationService == null) {
      return Optional.empty();
    }
    final var configuration = configurationService.getCurrentClusterConfiguration();
    return configuration == null ? Optional.empty() : configuration.clusterId();
  }
}
