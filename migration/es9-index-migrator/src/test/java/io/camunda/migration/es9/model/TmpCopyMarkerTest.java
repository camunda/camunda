/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import io.camunda.migration.es9.model.TmpCopy.CloneSpec;
import io.camunda.migration.es9.model.TmpCopy.Marker;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class TmpCopyMarkerTest {

  @Test
  void shouldParseAMarkerWithoutCloneSpecEntries() {
    // given: a complete copy whose swap has not started, so that the two flags differ
    final var map =
        Map.of(
            "source_name",
            "source",
            "baselines",
            Map.of("0", 5, "1", 7),
            "copy_complete",
            true,
            "swap_started",
            false);

    // when
    final var marker = Marker.parse(map);

    // then
    assertThat(marker).isEqualTo(new Marker("source", Map.of("0", 5L, "1", 7L), true, false));
  }

  @Test
  void shouldParseAMarkerWithCloneSpecEntries() {
    // given
    final var map =
        Map.of(
            "source_name",
            "source",
            "baselines",
            Map.of("0", 5),
            "copy_complete",
            true,
            "swap_started",
            false,
            "doc_count",
            20,
            "aliases",
            Map.of("alias", Map.of("is_hidden", true)),
            "blocks",
            Map.of("index.blocks.write", "true"),
            "lifecycle",
            Map.of("index.lifecycle.name", "policy"));

    // when
    final var marker = Marker.parse(map);

    // then
    final var cloneSpec =
        new CloneSpec(
            20,
            Map.of("alias", Map.of("is_hidden", true)),
            Map.of("index.blocks.write", "true"),
            Map.of("index.lifecycle.name", "policy"));
    assertThat(marker).isEqualTo(new Marker("source", Map.of("0", 5L), true, false, cloneSpec));
  }

  @Test
  void shouldTreatAMarkerWithoutProgressAsNotStarted() {
    // given
    final var map = Map.of("source_name", "source", "baselines", Map.of("0", 5));

    // when
    final var marker = Marker.parse(map);

    // then
    assertThat(marker).isEqualTo(new Marker("source", Map.of("0", 5L), false, false));
  }

  @Test
  void shouldReadNoCloneSpecFromAMarkerThatLacksAPartOfIt() {
    // given: the aliases, the blocks and the lifecycle are missing
    final var map = Map.of("source_name", "source", "baselines", Map.of("0", 5), "doc_count", 20);

    // when
    final var marker = Marker.parse(map);

    // then
    assertThat(marker).isNotNull();
    assertThat(marker.cloneSpec()).isNull();
  }

  @Test
  void shouldNotAcceptAMarkerWithoutBaselines() {
    // when / then
    assertThat(Marker.parse(Map.of("source_name", "source"))).isNull();
  }

  @Test
  void shouldNotAcceptAMarkerWithABaselineThatIsNotANumber() {
    // when / then
    assertThat(Marker.parse(Map.of("source_name", "source", "baselines", Map.of("0", "five"))))
        .isNull();
  }

  @Test
  void shouldWriteTheKeysThatAMarkerOfAnEarlierRunHas() {
    // given
    final var cloneSpec =
        new CloneSpec(
            20,
            Map.of("alias", Map.of("is_hidden", true)),
            Map.of("index.blocks.write", "true"),
            Map.of("index.lifecycle.name", "policy"));
    final var marker = new Marker("source", Map.of("0", 5L), true, false, cloneSpec);

    // when
    final var map = marker.toMap();

    // then: the keys are what is on disk, so a renamed constant must not go unnoticed
    assertThat(map)
        .containsOnly(
            entry("source_name", "source"),
            entry("baselines", Map.of("0", 5L)),
            entry("copy_complete", true),
            entry("swap_started", false),
            entry("doc_count", 20L),
            entry("aliases", Map.of("alias", Map.of("is_hidden", true))),
            entry("blocks", Map.of("index.blocks.write", "true")),
            entry("lifecycle", Map.of("index.lifecycle.name", "policy")));
  }
}
