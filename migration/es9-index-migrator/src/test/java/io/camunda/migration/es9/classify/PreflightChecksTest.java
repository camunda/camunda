/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.migration.es9.MigratorSettings;
import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.IndexInfo;
import io.camunda.migration.es9.model.TmpCopy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class PreflightChecksTest {

  private static final int REQUIRED_FREE_SHARDS = MigratorSettings.DEFAULT_REQUIRED_FREE_SHARDS;

  private static Classification of(
      final String name, final boolean closed, final int shards, final Action action) {
    return new Classification(
        new IndexInfo(name, closed, false, false, 1, 1, false), action, Group.OC);
  }

  @ParameterizedTest
  @CsvSource({
    "7.17.29,true",
    "8.0.0,true",
    "8.18.9,true",
    "8.19.0,false",
    "8.19.0-SNAPSHOT,false",
    "8.19.23,false",
    "9.0.0,false"
  })
  void shouldTellWhetherTheServerIsBelow819(final String version, final boolean below) {
    assertThat(PreflightChecks.isBelow819(version)).isEqualTo(below);
  }

  @Test
  void shouldAllowMigrationWithinBudget() {
    // given
    final var classified = List.of(of("analytics_state", false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 100, 1000, REQUIRED_FREE_SHARDS)).isEmpty();
  }

  @Test
  void shouldAllowExactlyTheRequiredFreeShards() {
    // when / then
    assertThat(
            PreflightChecks.blockers(
                List.of(), 1000 - REQUIRED_FREE_SHARDS, 1000, REQUIRED_FREE_SHARDS))
        .isEmpty();
  }

  @Test
  void shouldBlockWhenFewerThanTheRequiredShardsAreFree() {
    // when / then
    assertThat(
            PreflightChecks.blockers(
                List.of(), 1000 - REQUIRED_FREE_SHARDS + 1, 1000, REQUIRED_FREE_SHARDS))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.SHARD_BUDGET_EXCEEDED.code())
        .contains(
            "%d shards are free of the limit 1000, %d are required"
                .formatted(REQUIRED_FREE_SHARDS - 1, REQUIRED_FREE_SHARDS));
  }

  @Test
  void shouldNotCheckTheFreeShardsWhenNoneAreRequired() {
    // when / then
    assertThat(PreflightChecks.blockers(List.of(), 999, 1000, 0)).isEmpty();
  }

  @Test
  void shouldBlockClosedIndex() {
    // given
    final var classified = List.of(of("analytics_state", true, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 100, 1000, REQUIRED_FREE_SHARDS))
        .singleElement()
        .asString()
        .contains(ReasonCode.CLOSED_INDEX.with("analytics_state"));
  }

  @Test
  void shouldBlockTemporaryNameOver255Bytes() {
    // given: 255 bytes only fit the name itself, the temporary prefix pushes it over
    final var name = "a".repeat(255 - TmpCopy.TMP_PREFIX.length() + 1);
    final var classified = List.of(of(name, false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, REQUIRED_FREE_SHARDS))
        .singleElement()
        .asString()
        .contains("255 bytes");
  }

  @Test
  void shouldNotBlockATemporaryNameOfExactly255Bytes() {
    // given
    final var name = "a".repeat(255 - TmpCopy.TMP_PREFIX.length());
    final var classified = List.of(of(name, false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, REQUIRED_FREE_SHARDS)).isEmpty();
  }

  @Test
  void shouldNotNeedATemporaryNameForAnIndexThatIsNotCopied() {
    // given: a deleted index gets no temporary copy
    final var name = "a".repeat(255);
    final var classified = List.of(of(name, false, 1, Action.DELETE));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, REQUIRED_FREE_SHARDS)).isEmpty();
  }

  @Test
  void shouldBlockIndexInNoGroup() {
    // given
    final var classified = List.of(of("foo", false, 1, Action.BLOCKED));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, REQUIRED_FREE_SHARDS))
        .singleElement()
        .asString()
        .contains(ReasonCode.UNKNOWN_INDEX.with("foo"));
  }

  @Test
  void shouldBlockUnreadableIndex() {
    // given
    final var unreadable =
        new Classification(
            new IndexInfo("zeebe-record-job", false, true, false, -1, 1, false),
            Action.BLOCKED,
            null);

    // when / then
    assertThat(PreflightChecks.blockers(List.of(unreadable), 10, 1000, REQUIRED_FREE_SHARDS))
        .singleElement()
        .asString()
        .contains(ReasonCode.UNKNOWN_INDEX.with("zeebe-record-job is unreadable"));
  }

  @Test
  void shouldBlockMissingSourceNextToCopyThatHasNoSwapStarted() {
    // given
    final var missing = TmpCopy.Source.missing();

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(false, missing))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.UNRECOVERABLE_SWAP.with("analytics_state"));
  }

  @Test
  void shouldBlockSourceThatChangedAfterSwapStarted() {
    // given
    final var changed =
        TmpCopy.Source.builder()
            .exists(true)
            .pre8(true)
            .nonEmpty(true)
            .changedSinceBaselines(true)
            .build();

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(true, changed))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.SWAP_CONFLICT.with("analytics_state"));
  }

  @Test
  void shouldNotCallASourceThatIsNotPre8AConflictWhenItChanged() {
    // given: only a pre-8 source is compared with the baselines
    final var recreated =
        TmpCopy.Source.builder().exists(true).nonEmpty(true).changedSinceBaselines(true).build();

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(true, recreated))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.FRESH_NONEMPTY_INDEX.with("analytics_state"));
  }

  @Test
  void shouldBlockFreshNonEmptySourceAfterSwapStarted() {
    // given
    final var fresh = TmpCopy.Source.builder().exists(true).nonEmpty(true).build();

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(true, fresh))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.FRESH_NONEMPTY_INDEX.with("analytics_state"));
  }

  @Test
  void shouldNotBlockStatesThatMigrateRecoversFrom() {
    // given: the swap did not start and the source is there; swap started and the source is
    // unchanged; swap started and the clone carries the marker
    final var unchanged = TmpCopy.Source.builder().exists(true).pre8(true).nonEmpty(true).build();
    final var clone =
        TmpCopy.Source.builder().exists(true).nonEmpty(true).cloneOfTheCopy(true).build();

    // when / then
    assertThat(
            PreflightChecks.tmpBlockers(
                List.of(copy(false, unchanged), copy(true, unchanged), copy(true, clone))))
        .isEmpty();
  }

  private static TmpCopy copy(final boolean swapStarted, final TmpCopy.Source source) {
    return new TmpCopy(
        "es9-migration-tmp-analytics_state",
        new TmpCopy.Marker("analytics_state", Map.of("0", 5L), swapStarted, swapStarted),
        source);
  }

  @Test
  void shouldBlockAMarkerlessCopyWhoseSourceIsNotCopied() {
    // when
    final var blockers =
        PreflightChecks.markerlessCopyBlockers(
            List.of("es9-migration-tmp-gone", "es9-migration-tmp-copied"), Set.of("copied"));

    // then
    assertThat(blockers)
        .singleElement()
        .satisfies(
            blocker ->
                assertThat(blocker)
                    .isEqualTo(
                        ReasonCode.UNKNOWN_INDEX.with(
                            "es9-migration-tmp-gone has no readable marker and its source is not"
                                + " a pre-8 index to copy")));
  }

  @Test
  void shouldNotBlockAMarkerlessCopyWhoseSourceIsCopiedAgain() {
    // when / then
    assertThat(
            PreflightChecks.markerlessCopyBlockers(
                List.of("es9-migration-tmp-copied"), Set.of("copied")))
        .isEmpty();
  }
}
