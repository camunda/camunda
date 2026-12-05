/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import static org.assertj.core.api.Assertions.assertThat;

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

  private static Classification of(
      final String name, final boolean closed, final int shards, final Action action) {
    return new Classification(
        new IndexInfo(name, closed, false, false, 1, false, shards, 1), action, Group.OC);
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
    assertThat(PreflightChecks.blockers(classified, 100, 1000, 0, Set.of())).isEmpty();
  }

  @Test
  void shouldBlockClosedIndex() {
    // given
    final var classified = List.of(of("analytics_state", true, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 100, 1000, 0, Set.of()))
        .singleElement()
        .asString()
        .contains(ReasonCode.CLOSED_INDEX.with("analytics_state"));
  }

  @Test
  void shouldBlockTemporaryNameOver255Bytes() {
    // given: 255 bytes only fit the name itself, the temporary prefix pushes it over
    final var name = "a".repeat(255 - PreflightChecks.TMP_PREFIX.length() + 1);
    final var classified = List.of(of(name, false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, 0, Set.of()))
        .singleElement()
        .asString()
        .contains("255 bytes");
  }

  @Test
  void shouldBlockWhenPeakExceedsLimitMinusMargin() {
    // given: margin is 50, so the budget is 950; peak = 900 + 2*30 = 960
    final var classified = List.of(of("zeebe-record-job", false, 30, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 900, 1000, 0, Set.of()))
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
    assertThat(PreflightChecks.blockers(classified, 900, 1000, 0, Set.of())).isEmpty();
  }

  @Test
  void shouldNotBlockOnTheMarginWhenThereIsNothingToCopy() {
    // given: 975 of 1000 shards is inside the margin, but nothing is added
    assertThat(PreflightChecks.blockers(List.of(), 975, 1000, 0, Set.of())).isEmpty();
  }

  @Test
  void shouldBlockWhenFinishingAnInterruptedSwapClonesMoreThanTheBudgetHolds() {
    // given: 940 current shards include a temporary copy of 100, whose clone needs them again
    assertThat(PreflightChecks.blockers(List.of(), 940, 1000, 100, Set.of()))
        .singleElement()
        .asString()
        .contains("1040 shards");
  }

  @Test
  void shouldNotCopyAgainASourceThatFinishingAnInterruptedSwapReplaces() {
    // given: the source of 20 shards would not fit a second time, but its copy already exists
    final var classified = List.of(of("optimize-a", false, 10, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 960, 1000, 0, Set.of())).hasSize(1);
    assertThat(PreflightChecks.blockers(classified, 960, 1000, 0, Set.of("optimize-a"))).isEmpty();
  }

  @Test
  void shouldAllowAnInterruptedSwapWhoseCloneFits() {
    assertThat(PreflightChecks.blockers(List.of(), 800, 1000, 100, Set.of())).isEmpty();
  }

  @Test
  void shouldNotBlockATemporaryNameOfExactly255Bytes() {
    // given
    final var name = "a".repeat(255 - PreflightChecks.TMP_PREFIX.length());
    final var classified = List.of(of(name, false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, 0, Set.of())).isEmpty();
  }

  @Test
  void shouldNotNeedATemporaryNameForAnIndexThatIsNotCopied() {
    // given: a deleted index gets no temporary copy
    final var name = "a".repeat(255);
    final var classified = List.of(of(name, false, 1, Action.DELETE));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, 0, Set.of())).isEmpty();
  }

  @Test
  void shouldAllowAPeakThatReachesTheMarginExactly() {
    // given: a copy of 2 shards, and a margin that leaves 950 of 1000
    final var classified = List.of(of("analytics_state", false, 1, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 948, 1000, 0, Set.of())).isEmpty();
    assertThat(PreflightChecks.blockers(classified, 949, 1000, 0, Set.of())).hasSize(1);
  }

  @Test
  void shouldSizeThePeakByTheLargestCopyNotByAllOfThem() {
    // given: the copy is sequential, so three copies of 10 shards need 10 at a time
    final var classified =
        List.of(
            of("optimize-a", false, 5, Action.COPY),
            of("optimize-b", false, 5, Action.COPY),
            of("optimize-c", false, 5, Action.COPY));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 935, 1000, 0, Set.of())).isEmpty();
  }

  @Test
  void shouldBlockIndexInNoGroup() {
    // given
    final var classified = List.of(of("foo", false, 1, Action.BLOCKED));

    // when / then
    assertThat(PreflightChecks.blockers(classified, 10, 1000, 0, Set.of()))
        .singleElement()
        .asString()
        .contains(ReasonCode.UNKNOWN_INDEX.with("foo"));
  }

  @Test
  void shouldBlockUnreadableIndex() {
    // given
    final var unreadable =
        new Classification(
            new IndexInfo("zeebe-record-job", false, true, false, -1, false, 1, 1),
            Action.BLOCKED,
            null);

    // when / then
    assertThat(PreflightChecks.blockers(List.of(unreadable), 10, 1000, 0, Set.of()))
        .singleElement()
        .asString()
        .contains(ReasonCode.UNKNOWN_INDEX.with("zeebe-record-job is unreadable"));
  }

  @Test
  void shouldBlockMissingSourceNextToCopyThatHasNoSwapStarted() {
    // given
    final var missing = new TmpCopy.Source(false, false, false, false, false);

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(false, missing))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.UNRECOVERABLE_SWAP.with("analytics_state"));
  }

  @Test
  void shouldBlockSourceThatChangedAfterSwapStarted() {
    // given
    final var changed = new TmpCopy.Source(true, true, true, false, true);

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(true, changed))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.SWAP_CONFLICT.with("analytics_state"));
  }

  @Test
  void shouldNotCallASourceThatIsNotPre8AConflictWhenItChanged() {
    // given: only a pre-8 source is compared with the baselines
    final var recreated = new TmpCopy.Source(true, false, true, false, true);

    // when / then
    assertThat(PreflightChecks.tmpBlockers(List.of(copy(true, recreated))))
        .singleElement()
        .asString()
        .startsWith(ReasonCode.FRESH_NONEMPTY_INDEX.with("analytics_state"));
  }

  @Test
  void shouldBlockFreshNonEmptySourceAfterSwapStarted() {
    // given
    final var fresh = new TmpCopy.Source(true, false, true, false, false);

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
    final var unchanged = new TmpCopy.Source(true, true, true, false, false);
    final var clone = new TmpCopy.Source(true, false, true, true, false);

    // when / then
    assertThat(
            PreflightChecks.tmpBlockers(
                List.of(copy(false, unchanged), copy(true, unchanged), copy(true, clone))))
        .isEmpty();
  }

  private static TmpCopy copy(final boolean swapStarted, final TmpCopy.Source source) {
    return new TmpCopy(
        "es9-migration-tmp-analytics_state",
        new TmpCopy.Marker("analytics_state", Map.of("0", 5L), swapStarted),
        source);
  }
}
