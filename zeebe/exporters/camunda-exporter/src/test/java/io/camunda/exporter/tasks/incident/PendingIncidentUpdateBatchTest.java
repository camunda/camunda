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
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PendingIncidentUpdateBatchTest {
  private static final Integer NO_ORDINAL = null;
  private static final Integer ORDINAL = 1001;
  private static final Integer OTHER_ORDINAL = 1002;

  @Test
  void shouldCreateEmptyBatchWhenNoUpdates() {
    // given
    final var updates = List.<PendingIncidentUpdate>of();

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch).isEqualTo(new PendingIncidentUpdateBatch(null, Map.of(), Map.of()));
  }

  @Test
  void shouldCreateBatchFromUpdates() {
    // given
    final var updates =
        List.of(
            new PendingIncidentUpdate(1L, 100L, NO_ORDINAL, "CREATED"),
            new PendingIncidentUpdate(2L, 110L, NO_ORDINAL, "RESOLVE"),
            new PendingIncidentUpdate(1L, 200L, NO_ORDINAL, "RESOLVED"),
            new PendingIncidentUpdate(3L, 205L, NO_ORDINAL, "MIGRATED"),
            new PendingIncidentUpdate(4L, 210L, NO_ORDINAL, "CREATED"));

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch)
        .isEqualTo(
            new PendingIncidentUpdateBatch(
                210L,
                Map.of(),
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
    final var updates = List.of(new PendingIncidentUpdate(1L, 100L, NO_ORDINAL, "CREATE"));

    // when/then
    assertThatThrownBy(() -> PendingIncidentUpdateBatch.from(updates))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "Pending incident has a new state of [CREATE], which is not a valid IncidentState");
  }

  @Test
  void shouldCreateBatchFromUpdatesWhenStorageOrdinalsPresent() {
    // given
    final var updates =
        List.of(
            new PendingIncidentUpdate(1L, 100L, ORDINAL, "CREATED"),
            new PendingIncidentUpdate(2L, 110L, NO_ORDINAL, "RESOLVE"),
            new PendingIncidentUpdate(1L, 200L, ORDINAL, "RESOLVED"),
            new PendingIncidentUpdate(3L, 205L, NO_ORDINAL, "MIGRATED"),
            new PendingIncidentUpdate(4L, 210L, OTHER_ORDINAL, "CREATED"));

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch)
        .isEqualTo(
            new PendingIncidentUpdateBatch(
                205L,
                Map.of(ORDINAL, 200L, OTHER_ORDINAL, 210L),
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
  void shouldHaveNullHighestPositionWhenOnlyStorageOrdinalsPresent() {
    // given
    final var updates = List.of(new PendingIncidentUpdate(1L, 100L, ORDINAL, "CREATED"));

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch)
        .isEqualTo(
            new PendingIncidentUpdateBatch(
                null, Map.of(ORDINAL, 100L), Map.of(1L, IncidentState.ACTIVE)));
  }

  @Test
  void shouldTreatExplicitMainIndexOrdinalAsMainPosition() {
    // given
    final var updates =
        List.of(
            new PendingIncidentUpdate(1L, 100L, StorageOrdinalRelated.MAIN_INDEX, "CREATED"),
            new PendingIncidentUpdate(2L, 110L, NO_ORDINAL, "CREATED"),
            new PendingIncidentUpdate(3L, 120L, StorageOrdinalRelated.MAIN_INDEX, "CREATED"));

    // when
    final var batch = PendingIncidentUpdateBatch.from(updates);

    // then
    assertThat(batch)
        .isEqualTo(
            new PendingIncidentUpdateBatch(
                120L,
                Map.of(),
                Map.of(
                    1L, IncidentState.ACTIVE, 2L, IncidentState.ACTIVE, 3L, IncidentState.ACTIVE)));
  }
}
