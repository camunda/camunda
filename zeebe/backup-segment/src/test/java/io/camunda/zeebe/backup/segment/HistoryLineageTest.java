/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class HistoryLineageTest {

  private static final UUID H0 = UUID.fromString("01960000-0000-7000-8000-000000000000");
  private static final UUID H1 = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final UUID H2 = UUID.fromString("01960000-0000-7000-8000-000000000002");
  private static final UUID H3 = UUID.fromString("01960000-0000-7000-8000-000000000003");

  private static final Instant TIMESTAMP = Instant.parse("2026-01-01T12:34:56.789Z");

  @Test
  void shouldResolveLineageAcrossForkChainIncludingEmptyForks() throws IOException {
    // given
    final HistoryLineage.ManifestLoader loader = forkChainLoader();

    // when
    final var lineage = HistoryLineage.resolve(H3, 1, 400, loader);

    // then
    assertThat(lineage.stretches())
        .containsExactly(
            new Stretch(H0, 0, 100),
            new Stretch(H1, 100, 100),
            new Stretch(H2, 100, 250),
            new Stretch(H3, 250, 400));
  }

  @Test
  void shouldOmitDescendantForkWhenTargetIsBeforeForkIndex() throws IOException {
    // given
    final HistoryLineage.ManifestLoader loader = forkChainLoader();

    // when
    final var lineage = HistoryLineage.resolve(H3, 1, 200, loader);

    // then
    assertThat(lineage.stretches())
        .containsExactly(
            new Stretch(H0, 0, 100), new Stretch(H1, 100, 100), new Stretch(H2, 100, 200));
  }

  @Test
  void shouldRetainEmptyForksWhenTargetMatchesForkIndex() throws IOException {
    // given
    final HistoryLineage.ManifestLoader loader = forkChainLoader();

    // when
    final var lineage = HistoryLineage.resolve(H2, 1, 100, loader);

    // then
    assertThat(lineage.stretches())
        .containsExactly(
            new Stretch(H0, 0, 100), new Stretch(H1, 100, 100), new Stretch(H2, 100, 100));
  }

  @Test
  void shouldRejectCycleInHistoryLineage() {
    // given
    final var manifests =
        Map.of(
            H1, HistoryManifest.fork(H1, 1, H2, 10, 10, TIMESTAMP),
            H2, HistoryManifest.fork(H2, 1, H1, 5, 5, TIMESTAMP));

    // when / then
    assertThatThrownBy(() -> HistoryLineage.resolve(H1, 1, 20, (id, p) -> manifests.get(id)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("ancestor");
  }

  @Test
  void shouldFailWhenHistoryManifestIsMissing() {
    // given
    final HistoryLineage.ManifestLoader missingLoader = (id, p) -> null;

    // when / then
    assertThatThrownBy(() -> HistoryLineage.resolve(H1, 1, 20, missingLoader))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Missing");
  }

  @Test
  void shouldFailWhenLoadedManifestHasWrongPartitionId() {
    // given
    final var wrongPartition = HistoryManifest.root(H1, 2, TIMESTAMP);

    // when / then
    assertThatThrownBy(() -> HistoryLineage.resolve(H1, 1, 20, (id, p) -> wrongPartition))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("partition");
  }

  private static HistoryLineage.ManifestLoader forkChainLoader() {
    final var manifests =
        Map.of(
            H0, HistoryManifest.root(H0, 1, TIMESTAMP),
            H1, HistoryManifest.fork(H1, 1, H0, 100, 100, TIMESTAMP),
            H2, HistoryManifest.fork(H2, 1, H1, 100, 100, TIMESTAMP),
            H3, HistoryManifest.fork(H3, 1, H2, 250, 250, TIMESTAMP));
    return (id, p) -> manifests.get(id);
  }
}
