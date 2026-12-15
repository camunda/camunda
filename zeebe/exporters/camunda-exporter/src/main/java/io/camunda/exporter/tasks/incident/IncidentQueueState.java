/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import java.util.Map;

public record IncidentQueueState(
    long fromPosition, Map<Integer, Long> storageOrdinalFromPositions) {
  public static IncidentQueueState of(final long position) {
    return of(position, Map.of());
  }

  public static IncidentQueueState of(
      final long position, final Map<Integer, Long> storageOrdinalFromPositions) {
    return new IncidentQueueState(position, storageOrdinalFromPositions);
  }

  public static IncidentQueueState none() {
    return of(-1L);
  }
}
