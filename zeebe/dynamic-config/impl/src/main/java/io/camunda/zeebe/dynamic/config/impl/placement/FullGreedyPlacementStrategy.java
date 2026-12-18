/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import java.util.Objects;

/**
 * Full greedy descending-share reference strategy. Ignores current placement and assigns each
 * partition (ordered by share descending, then {@link io.camunda.cluster.PartitionId}) to the
 * {@code replicationFactor} currently least-loaded brokers.
 */
final class FullGreedyPlacementStrategy implements PlacementStrategy {

  @Override
  public ZonePlacement plan(final ZoneState current, final DesiredZone desired) {
    Objects.requireNonNull(current, "current must not be null");
    Objects.requireNonNull(desired, "desired must not be null");
    if (desired.partitions().isEmpty()) {
      return ZonePlacement.empty();
    }
    PlacementSupport.validateFeasibilityLowerBounds(desired);
    final var layout = PlacementSupport.greedyDescendingShareLayout(desired, true);
    final var target = new ZonePlacement(layout);
    PlacementSupport.verifyTargetInvariants(target, desired);
    return target;
  }
}
