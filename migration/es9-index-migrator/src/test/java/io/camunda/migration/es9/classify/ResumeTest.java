/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.migration.es9.classify.Resume.Step;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.model.TmpCopy;
import io.camunda.migration.es9.model.TmpCopy.Source;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** One test per row of the crash-recovery table of the plan. */
final class ResumeTest {

  private static final Source MISSING = Source.missing();
  private static final Source OLD = Source.builder().exists(true).pre8(true).nonEmpty(true).build();
  private static final Source OLD_CHANGED =
      Source.builder().exists(true).pre8(true).nonEmpty(true).changedSinceBaselines(true).build();
  private static final Source CLONE =
      Source.builder().exists(true).nonEmpty(true).cloneOfTheCopy(true).build();
  private static final Source FRESH_EMPTY = Source.builder().exists(true).build();
  private static final Source FRESH_NON_EMPTY =
      Source.builder().exists(true).nonEmpty(true).build();
  private static final Source ES8_NO_MARKER = FRESH_NON_EMPTY;

  private static final TmpCopy.Marker CREATED = marker(false, false);
  private static final TmpCopy.Marker COPIED = marker(true, false);
  private static final TmpCopy.Marker SWAPPING = marker(true, true);

  @Test
  void shouldStartAtTheBeginningWhenTheSourceIsOldAndHasNoCopy() {
    assertThat(Resume.of(null, false, OLD)).isEqualTo(Resume.start());
  }

  @Test
  void shouldBeDoneWhenTheSourceIsAnEs8IndexWithNeitherMarkerNorCopy() {
    assertThat(Resume.of(null, false, ES8_NO_MARKER)).isEqualTo(Resume.step(Step.DONE));
  }

  @Test
  void shouldStripTheMarkerWhenTheCloneIsDoneAndTheCopyIsGone() {
    assertThat(Resume.of(null, false, CLONE)).isEqualTo(Resume.step(Step.STRIP_MARKER));
  }

  @Test
  void shouldContinueTheReindexWhenTheCopyIsNotComplete() {
    assertThat(Resume.of(CREATED, true, OLD)).isEqualTo(Resume.step(Step.CONTINUE_REINDEX));
  }

  @Test
  void shouldRecheckTheSourceWhenTheCopyIsCompleteButTheSwapNotStarted() {
    assertThat(Resume.of(COPIED, true, OLD)).isEqualTo(Resume.step(Step.CONTINUE_AFTER_COPY));
  }

  @Test
  void shouldSwapWhenTheSwapStartedAndTheSourceIsStillTheOldUnchangedIndex() {
    assertThat(Resume.of(SWAPPING, true, OLD)).isEqualTo(Resume.step(Step.SWAP_IF_UNCHANGED));
  }

  @Test
  void shouldHoldWhenTheSwapStartedAndTheOldSourceChanged() {
    assertThat(Resume.of(SWAPPING, true, OLD_CHANGED).holdReason())
        .isEqualTo(ReasonCode.SWAP_CONFLICT);
  }

  @Test
  void shouldFinishTheCloneWhenTheSwapStartedAndTheSourceIsOurClone() {
    assertThat(Resume.of(SWAPPING, true, CLONE)).isEqualTo(Resume.step(Step.FINISH_CLONE));
  }

  @Test
  void shouldRollForwardWhenTheSourceIsMissingAfterTheSwapStarted() {
    assertThat(Resume.of(SWAPPING, true, MISSING)).isEqualTo(Resume.step(Step.ROLL_FORWARD));
  }

  @Test
  void shouldReplaceAnEmptyFreshSourceWhenTheSwapStarted() {
    assertThat(Resume.of(SWAPPING, true, FRESH_EMPTY))
        .isEqualTo(Resume.step(Step.DELETE_SOURCE_THEN_ROLL_FORWARD));
  }

  @Test
  void shouldHoldWhenTheSwapStartedAndTheSourceIsANewNonEmptyIndex() {
    assertThat(Resume.of(SWAPPING, true, FRESH_NON_EMPTY).holdReason())
        .isEqualTo(ReasonCode.FRESH_NONEMPTY_INDEX);
  }

  @Test
  void shouldHoldWhenTheSourceIsMissingAndTheSwapNeverStarted() {
    assertThat(Resume.of(COPIED, true, MISSING).holdReason())
        .isEqualTo(ReasonCode.UNRECOVERABLE_SWAP);
    assertThat(Resume.of(CREATED, true, MISSING).holdReason())
        .isEqualTo(ReasonCode.UNRECOVERABLE_SWAP);
  }

  @Test
  void shouldDeleteTheCopyWhenAnEs8SourceStandsNextToACopyThatNeverSwapped() {
    assertThat(Resume.of(COPIED, true, ES8_NO_MARKER)).isEqualTo(Resume.step(Step.DELETE_COPY));
    assertThat(Resume.of(COPIED, true, CLONE)).isEqualTo(Resume.step(Step.DELETE_COPY));
  }

  @Test
  void shouldDeleteACopyWithoutReadableMarkerWhateverTheSourceIs() {
    for (final var source : new Source[] {OLD, MISSING, FRESH_NON_EMPTY, CLONE}) {
      assertThat(Resume.of(null, true, source)).isEqualTo(Resume.step(Step.DELETE_COPY));
    }
  }

  @Test
  void shouldHaveNothingToDoWhenNeitherTheSourceNorACopyExists() {
    assertThat(Resume.of(null, false, MISSING)).isEqualTo(Resume.step(Step.DONE));
  }

  private static TmpCopy.Marker marker(final boolean copyComplete, final boolean swapStarted) {
    return new TmpCopy.Marker("source", Map.of("0", 1L), copyComplete, swapStarted);
  }
}
