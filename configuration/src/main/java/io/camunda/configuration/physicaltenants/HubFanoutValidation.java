/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import java.time.Duration;
import java.util.Map;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The fan-out client of Hub polls with {@code camunda.hub.fanout.poll-wait} and waits {@code
 * camunda.hub.fanout.backoff} after a failed poll; both must be positive. They cannot be set per
 * physical tenant, so every tenant carries the ones of the root.
 */
@NullMarked
final class HubFanoutValidation implements CrossTenantValidation {

  @Override
  public void validate(final Map<String, Camunda> resolvedByTenant) {
    if (resolvedByTenant.isEmpty()) {
      return;
    }
    final var fanout = resolvedByTenant.values().iterator().next().getHub().getFanout();
    requirePositive("poll-wait", fanout.getPollWait());
    requirePositive("backoff", fanout.getBackoff());
  }

  private static void requirePositive(final String name, final @Nullable Duration value) {
    if (value == null || value.isZero() || value.isNegative()) {
      throw new UnifiedConfigurationException(
          "Expected 'camunda.hub.fanout.%s' to be positive, but it is '%s'."
              .formatted(name, value));
    }
  }
}
