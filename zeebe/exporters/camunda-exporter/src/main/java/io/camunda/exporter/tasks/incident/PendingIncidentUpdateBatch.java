/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import io.camunda.webapps.schema.entities.incident.IncidentState;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A batch of pending incident updates fetched from the post importer queue. The {@code
 * highestPosition} returns the greatest position of the updates fetched, and the states are keyed
 * by incident key.
 */
public record PendingIncidentUpdateBatch(
    long highestPosition, Map<Long, IncidentState> newIncidentStates) {
  static PendingIncidentUpdateBatch from(final List<PendingIncidentUpdate> updates) {
    // if there are multiple updates for a given incident, keep the latest one only; assuming no
    // bugs in the engine, this means it can only be CREATED -> RESOLVED. Since our search results
    // are sorted by position, we know the latest will necessarily be the actual "latest" (as in,
    // wall clock) result
    final Map<Long, IncidentState> newIncidentStates = new HashMap<>();
    var highestPosition = -1L;
    for (final var update : updates) {
      final var newState = IncidentState.createFrom(update.intent());
      if (newState == null) {
        final var errMsg =
            String.format(
                "Pending incident has a new state of [%s], which is not a valid IncidentState, should be one of %s",
                update.intent(), Arrays.toString(IncidentState.values()));
        throw new IllegalStateException(errMsg);
      }
      newIncidentStates.put(update.key(), IncidentState.createFrom(update.intent()));
      if (update.position() > highestPosition) {
        highestPosition = update.position();
      }
    }
    return new PendingIncidentUpdateBatch(highestPosition, newIncidentStates);
  }
}
