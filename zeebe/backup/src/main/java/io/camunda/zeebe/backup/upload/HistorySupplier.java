/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Supplies the active backup history identity for a partition's tenant.
 *
 * <p>Returns {@link Optional#empty()} when cluster identity is not yet known so uploads defer
 * safely rather than writing under a placeholder cluster prefix.
 */
@FunctionalInterface
public interface HistorySupplier {

  /** Returns the active backup history, or empty if cluster identity is not yet available. */
  Optional<HistoryInfo> current();

  /**
   * Immutable descriptor of an active backup history.
   *
   * @param clusterId canonical cluster identifier (non-blank)
   * @param tenantId physical tenant identifier (non-blank)
   * @param historyId unique identifier of this history stream
   * @param createdAt creation timestamp recorded in the history manifest
   */
  record HistoryInfo(String clusterId, String tenantId, UUID historyId, Instant createdAt) {

    public HistoryInfo {
      Objects.requireNonNull(clusterId, "clusterId");
      Objects.requireNonNull(tenantId, "tenantId");
      Objects.requireNonNull(historyId, "historyId");
      Objects.requireNonNull(createdAt, "createdAt");
      if (clusterId.isBlank()) {
        throw new IllegalArgumentException("Expected non-blank clusterId");
      }
      if (tenantId.isBlank()) {
        throw new IllegalArgumentException("Expected non-blank tenantId");
      }
    }
  }
}
