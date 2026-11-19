/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.migration.es9.IndexClassifier.Action;
import io.camunda.migration.es9.IndexClassifier.Classification;
import java.util.List;
import org.junit.jupiter.api.Test;

final class PreflightChecksTest {

  private static Classification of(
      final String name, final boolean closed, final int shards, final Action action) {
    return new Classification(new IndexInfo(name, closed, 1, false, shards, 1), action, Group.OC);
  }

  @Test
  void shouldAllowMigrationWithinBudget() {
    // given
    final var classified = List.of(of("analytics_state", false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 100, 1000)).isEmpty();
  }

  @Test
  void shouldBlockClosedIndex() {
    // given
    final var classified = List.of(of("analytics_state", true, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 100, 1000))
        .singleElement()
        .asString()
        .contains("closed_index: analytics_state");
  }

  @Test
  void shouldBlockTemporaryNameOver255Bytes() {
    // given: 255 bytes only fit the name itself, the temporary prefix pushes it over
    final var name = "a".repeat(255 - PreflightChecks.TMP_PREFIX.length() + 1);
    final var classified = List.of(of(name, false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000))
        .singleElement()
        .asString()
        .contains("255 bytes");
  }

  @Test
  void shouldBlockWhenPeakExceedsLimitMinusMargin() {
    // given: margin is max(50, 2%) = 50, so the budget is 950; peak = 900 + 2*30 = 960
    final var classified = List.of(of("zeebe-record-job", false, 30, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 900, 1000))
        .singleElement()
        .asString()
        .contains("960 shards");
  }

  @Test
  void shouldCountIndicesThatMigrateDeletesFirstAsGone() {
    // given: the same peak of 960 is 900 - 20 + 60 = 940 after the delete frees 20 shards
    final var classified =
        List.of(
            of("zeebe-record-job", false, 30, Action.COPY),
            of("operate-user-1.2.0_", false, 10, Action.DELETE));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 900, 1000)).isEmpty();
  }

  @Test
  void shouldBlockIndexInNoGroup() {
    // given
    final var classified = List.of(of("foo", false, 1, Action.BLOCKED));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000))
        .singleElement()
        .asString()
        .contains("unknown_index: foo");
  }
}
