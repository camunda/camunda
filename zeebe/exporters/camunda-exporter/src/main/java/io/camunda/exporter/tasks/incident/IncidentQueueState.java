/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import java.util.Map;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public record IncidentQueueState(
    @Nullable Long fromPosition, Map<Integer, Long> storageOrdinalFromPositions) {
  public static IncidentQueueState of(final @Nullable Long fromPosition) {
    return of(fromPosition, Map.of());
  }

  public static IncidentQueueState of(
      final @Nullable Long fromPosition, final Map<Integer, Long> storageOrdinalFromPositions) {
    return new IncidentQueueState(fromPosition, storageOrdinalFromPositions);
  }

  public static IncidentQueueState none() {
    return of(null);
  }

  public long getFromPositionOrStart() {
    return fromPosition != null ? fromPosition : -1L;
  }
}
