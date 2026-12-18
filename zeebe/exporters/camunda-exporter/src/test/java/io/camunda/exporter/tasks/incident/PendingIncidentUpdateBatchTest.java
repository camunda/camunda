/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.webapps.schema.entities.incident.IncidentState;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PendingIncidentUpdateBatchTest {
  @Test
  void shouldCreateEmptyBatchWhenNoUpdates() {
    // given
    final var updates = List.<PendingIncidentUpdate>of();

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch).isEqualTo(new PendingIncidentUpdateBatch(-1L, Map.of()));
  }

  @Test
  void shouldCreateBatchFromUpdates() {
    // given
    final var updates =
        List.of(
            new PendingIncidentUpdate(1L, 100L, "CREATED"),
            new PendingIncidentUpdate(2L, 110L, "RESOLVE"),
            new PendingIncidentUpdate(1L, 200L, "RESOLVED"),
            new PendingIncidentUpdate(3L, 205L, "MIGRATED"),
            new PendingIncidentUpdate(4L, 210L, "CREATED"));

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch)
        .isEqualTo(
            new PendingIncidentUpdateBatch(
                210L,
                Map.of(
                    1L,
                    IncidentState.RESOLVED,
                    2L,
                    IncidentState.ACTIVE,
                    3L,
                    IncidentState.MIGRATED,
                    4L,
                    IncidentState.ACTIVE)));
  }

  @Test
  void shouldThrowExceptionIfIntentIsNotKnown() {
    // given
    final var updates = List.of(new PendingIncidentUpdate(1L, 100L, "CREATE"));

    // when/then
    assertThatThrownBy(() -> PendingIncidentUpdateBatch.from(updates))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "Pending incident has a new state of [CREATE], which is not a valid IncidentState");
  }
}
