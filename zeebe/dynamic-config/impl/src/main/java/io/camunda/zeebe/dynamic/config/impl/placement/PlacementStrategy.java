/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

/** Pure deterministic zone-local partition placement strategy. */
@FunctionalInterface
interface PlacementStrategy {

  /**
   * Computes a valid target placement for a single zone from its current state and desired spec.
   *
   * @throws InfeasiblePlacementException if the desired zone is infeasible or no valid plan was
   *     found
   */
  ZonePlacement plan(ZoneState current, DesiredZone desired);
}
