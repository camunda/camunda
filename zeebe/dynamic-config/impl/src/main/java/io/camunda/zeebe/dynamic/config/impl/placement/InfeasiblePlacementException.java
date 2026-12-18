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
 * Thrown when a placement strategy cannot produce a valid {@link ZonePlacement}, distinguishing
 * mathematically proven infeasibility, heuristic failure, and search budget exhaustion.
 */
final class InfeasiblePlacementException extends RuntimeException {

  private final Reason reason;

  private InfeasiblePlacementException(final Reason reason, final String message) {
    super(message);
    this.reason = Objects.requireNonNull(reason, "reason must not be null");
  }

  static InfeasiblePlacementException provenInfeasible(final String detail) {
    return new InfeasiblePlacementException(
        Reason.PROVEN_INFEASIBLE, "Infeasible placement: " + detail);
  }

  static InfeasiblePlacementException noPlanFound(final String detail) {
    return new InfeasiblePlacementException(
        Reason.NO_PLAN_FOUND, "No valid placement plan found: " + detail);
  }

  static InfeasiblePlacementException searchExhausted(final String detail) {
    return new InfeasiblePlacementException(
        Reason.SEARCH_EXHAUSTED, "Search budget exhausted: " + detail);
  }

  Reason reason() {
    return reason;
  }

  enum Reason {
    PROVEN_INFEASIBLE,
    NO_PLAN_FOUND,
    SEARCH_EXHAUSTED
  }
}
