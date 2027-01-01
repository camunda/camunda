/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ClusterInspector.MarkerScan;
import io.camunda.migration.es9.es.ClusterInspector.TmpMarked;
import io.camunda.migration.es9.es.Fence;
import io.camunda.migration.es9.es.IlmControl;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.StateDoc;
import io.camunda.migration.es9.es.SupersededException;
import io.camunda.migration.es9.es.SystemFeatureMigrator;
import io.camunda.migration.es9.es.SystemFeatureMigrator.Outcome;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.IndexInfo;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

final class MigrateExecutorTest {

  private final ClusterInspector inspector = mock(ClusterInspector.class);
  private final IndexDeleter deleter = mock(IndexDeleter.class);
  private final IndexClassifier classifier = mock(IndexClassifier.class);
  private final IndexCopier copier = mock(IndexCopier.class);
  private final Fence fence = mock(Fence.class);
  private final Quiescence quiescence = mock(Quiescence.class);
  private final IlmControl ilm = mock(IlmControl.class);
  private final SystemFeatureMigrator systemFeatures = mock(SystemFeatureMigrator.class);
  private final MigrateExecutor executor =
      new MigrateExecutor(
          inspector, deleter, classifier, copier, fence, quiescence, ilm, systemFeatures);

  @BeforeEach
  void givenHealthyCluster() throws IOException {
    when(fence.state()).thenReturn(new StateDoc("token", "job", StateDoc.RUNNING, null, Map.of()));
    markers(new MarkerScan(Set.of(), List.of()));
    when(quiescence.await()).thenReturn(Optional.empty());
    when(ilm.stop()).thenReturn(true);
    when(ilm.start()).thenReturn(true);
    when(systemFeatures.migrate()).thenReturn(Outcome.DONE);
  }

  @Test
  void shouldCopySmallestIndicesOfTheGroupFirst() {
    // given
    final var classified =
        List.of(
            classification("big", 1000, Action.COPY, Group.OC),
            classification("small", 1, Action.COPY, Group.OC),
            classification("tie-b", 10, Action.COPY, Group.OC),
            classification("tie-a", 10, Action.COPY, Group.OC),
            classification("other-group", 0, Action.COPY, Group.OPTIMIZE),
            classification("deleted", 0, Action.DELETE, Group.OC));

    // when
    final var order = MigrateExecutor.copyOrder(Group.OC, classified);

    // then
    assertThat(order).containsExactly("small", "tie-a", "tie-b", "big");
  }

  @Test
  void shouldExitCleanBeforeTouchingAnythingWhenTheClusterIsNotQuiet() throws IOException {
    // given
    when(quiescence.await()).thenReturn(Optional.of("snapshots [repo/snap-1] still after PT5M"));

    // when
    final var result = executor.run(Group.OC);

    // then: ILM is started first, an earlier pod may have stopped it and died
    assertThat(result)
        .isEqualTo(
            new ModeResult.NeedsHumanClean(
                ReasonCode.QUIESCENCE_TIMEOUT.with("snapshots [repo/snap-1] still after PT5M")));
    verify(ilm).start();
    verifyNoInteractions(deleter, copier);
    verify(fence, never()).write(any());
  }

  @Test
  void shouldExitUncleanWhenTheClusterIsNotQuietAndIlmCannotBeStartedAgain() throws IOException {
    // given: an earlier pod stopped ILM and died without leaving an unfinished copy
    when(quiescence.await()).thenReturn(Optional.of("snapshots [repo/snap-1] still after PT5M"));
    when(ilm.start()).thenReturn(false);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.ILM_NOT_STARTED.code());
    verifyNoInteractions(deleter, copier);
  }

  @Test
  void shouldExitUncleanWhenTheClusterIsNotQuietAndASystemFeaturesMigrationIsUnfinished()
      throws IOException {
    // given: a pod that died in the wait left a migration of the system indices running or failed
    when(quiescence.await()).thenReturn(Optional.of("snapshots [repo/snap-1] still after PT5M"));
    when(systemFeatures.isUnfinished()).thenReturn(true);

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.QUIESCENCE_TIMEOUT.code())
        .contains("system features");
    verifyNoInteractions(deleter, copier);
  }

  @Test
  void shouldExitCleanInTheOptimizeGroupWhenTheClusterIsNotQuietAndNothingIsRunning()
      throws IOException {
    // given
    when(quiescence.await()).thenReturn(Optional.of("snapshots [repo/snap-1] still after PT5M"));

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then: ILM belongs to the oc group, the optimize run never touches it
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanClean.class);
    verifyNoInteractions(ilm);
  }

  @Test
  void shouldExitUncleanWhenTheClusterIsNotQuietAndAnEarlierRunLeftAnInterruptedCopy()
      throws IOException {
    // given: an earlier pod died after it deleted the source and before it cloned the copy
    when(quiescence.await()).thenReturn(Optional.of("snapshots [repo/snap-1] still after PT5M"));
    markers(new MarkerScan(Set.of(), List.of(tmpCopy("operate-gone", true))));
    inGroup(Group.OC, "operate-gone");

    // when
    final var result = executor.run(Group.OC);

    // then: the apps must not start, an empty index could take the source's name
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.QUIESCENCE_TIMEOUT.code())
        .contains("operate-gone");
    verify(ilm, never()).start();
    verifyNoInteractions(deleter, copier);
  }

  @Test
  void shouldExitUncleanWhenTheClusterIsNotQuietAndATemporaryCopyHasNoReadableMarker()
      throws IOException {
    // given
    when(quiescence.await()).thenReturn(Optional.of("snapshots [repo/snap-1] still after PT5M"));
    markers(new MarkerScan(Set.of(), List.of(new TmpMarked("es9-migration-tmp-operate-x", null))));
    inGroup(Group.OC, "operate-x");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.QUIESCENCE_TIMEOUT.code())
        .contains("es9-migration-tmp-operate-x");
  }

  @Test
  void shouldLeaveIlmAloneWhenItDoesNotStopAndATemporaryCopyHasNoReadableMarker()
      throws IOException {
    // given
    when(ilm.stop()).thenReturn(false);
    markers(new MarkerScan(Set.of(), List.of(new TmpMarked("es9-migration-tmp-operate-x", null))));
    inGroup(Group.OC, "operate-x");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    verify(ilm, never()).start();
  }

  @Test
  void shouldExitUncleanWhenATemporaryCopyWithAMarkerOfAnotherGroupIsLeftForTheGroup()
      throws IOException {
    // given: the name belongs to the oc group, the marker points at a source of the other group
    classified();
    final var odd =
        new TmpMarked(
            "es9-migration-tmp-operate-x",
            new TmpCopy.Marker("optimize-y", Map.of("0", 1L), true, false));
    when(inspector.markers())
        .thenReturn(new MarkerScan(Set.of(), List.of()))
        .thenReturn(new MarkerScan(Set.of(), List.of(odd)));
    inGroup(Group.OC, "operate-x");
    inGroup(Group.OPTIMIZE, "optimize-y");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.LEFTOVER_STATE.code())
        .contains("es9-migration-tmp-operate-x");
  }

  @Test
  void shouldLeaveIlmAloneWhenItDoesNotStopAndAnEarlierRunLeftAnInterruptedCopy()
      throws IOException {
    // given
    when(ilm.stop()).thenReturn(false);
    markers(new MarkerScan(Set.of(), List.of(tmpCopy("operate-gone", true))));
    inGroup(Group.OC, "operate-gone");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.ILM_NOT_STOPPED.code())
        .contains("operate-gone");
    verify(ilm, never()).start();
    verifyNoInteractions(deleter, copier);
  }

  @Test
  void shouldStopIlmBeforeDeletingOrCopyingAndStartItAfterTheOcGroup() throws IOException {
    // given
    final var stale = classification("operate-stale", 0, Action.DELETE, Group.OC);
    final var live = classification("operate-live", 5, Action.COPY, Group.OC);
    classified(stale, live);
    when(copier.copy("operate-live")).thenReturn(true);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    final var order = inOrder(ilm, deleter, copier, fence);
    order.verify(ilm).stop();
    order.verify(deleter).deleteIndex("operate-stale");
    order.verify(copier).copy("operate-live");
    order.verify(ilm).start();
    order.verify(fence).delete();
  }

  @Test
  void shouldNeverTouchIlmInTheOptimizeGroup() throws IOException {
    // given
    classified();

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    verifyNoInteractions(ilm);
  }

  @Test
  void shouldMigrateTheSystemFeaturesAfterTheCopyInTheOptimizeGroupOnly() throws IOException {
    // given
    classified(classification("optimize-live", 5, Action.COPY, Group.OPTIMIZE));
    when(copier.copy("optimize-live")).thenReturn(true);

    // when
    final var optimize = executor.run(Group.OPTIMIZE);
    final var oc = executor.run(Group.OC);

    // then
    assertThat(optimize).isEqualTo(new ModeResult.Done());
    assertThat(oc).isEqualTo(new ModeResult.Done());
    final var order = inOrder(copier, systemFeatures, fence);
    order.verify(copier).copy("optimize-live");
    order.verify(systemFeatures).migrate();
    order.verify(fence).delete();
    verify(systemFeatures, times(1)).migrate();
  }

  @Test
  void shouldExitUncleanWhenTheSystemFeaturesMigrationFails() throws IOException {
    // given
    classified();
    when(systemFeatures.migrate()).thenReturn(Outcome.ERROR);

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.SYSTEM_FEATURES_ERROR.code());
    verify(fence, never()).write(any());
  }

  @Test
  void shouldExitUncleanWhenTheSystemFeaturesMigrationTimesOut() throws IOException {
    // given
    classified();
    when(systemFeatures.migrate()).thenReturn(Outcome.TIMEOUT);

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.SYSTEM_FEATURES_TIMEOUT.code());
  }

  @Test
  void shouldNotMigrateTheSystemFeaturesWhenACopyCannotBeVerified() throws IOException {
    // given
    classified(classification("optimize-live", 5, Action.COPY, Group.OPTIMIZE));
    when(copier.copy("optimize-live")).thenReturn(false);

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    verifyNoInteractions(systemFeatures);
  }

  @Test
  void shouldExitCleanWhenIlmDoesNotStopAndIsStartedAgain() throws IOException {
    // given
    when(ilm.stop()).thenReturn(false);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanClean.class);
    assertThat(((ModeResult.NeedsHumanClean) result).reason())
        .startsWith(ReasonCode.ILM_NOT_STOPPED.code());
    verify(ilm).start();
    verifyNoInteractions(deleter, copier);
  }

  @Test
  void shouldExitUncleanWhenIlmDoesNotStopAndCannotBeStartedAgain() throws IOException {
    // given: an index to copy, so that a run that went on would copy it
    when(ilm.stop()).thenReturn(false);
    when(ilm.start()).thenReturn(false);
    classified(classification("operate-live", 5, Action.COPY, Group.OC));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.ILM_NOT_STARTED.code());
    verifyNoInteractions(deleter, copier);
  }

  @Test
  void shouldExitUncleanAndRecordTheFailureWhenIlmCannotBeStartedAfterTheCopy() throws IOException {
    // given
    classified();
    when(ilm.start()).thenReturn(false);
    final ArgumentCaptor<UnaryOperator<StateDoc>> change = ArgumentCaptor.captor();

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.ILM_NOT_STARTED.code());
    verify(fence).write(change.capture());
    final var doc = new StateDoc("token", "job", StateDoc.RUNNING, null, Map.of());
    assertThat(change.getValue().apply(doc).outcome())
        .startsWith("failed:" + ReasonCode.ILM_NOT_STARTED.code());
  }

  @Test
  void shouldLeaveIlmStoppedWhenACopyCannotBeVerified() throws IOException {
    // given
    classified(classification("operate-live", 5, Action.COPY, Group.OC));
    when(copier.copy("operate-live")).thenReturn(false);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    verify(ilm, never()).start();
  }

  @Test
  void shouldDeleteTheStateDocumentWhenEverythingIsMigrated() throws IOException {
    // given
    classified();

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    verify(fence).delete();
    verify(fence, never()).write(any());
  }

  @Test
  void shouldScanAgainAndStartIlmOnlyAfterTheScanIsClean() throws IOException {
    // given
    classified(classification("operate-live", 5, Action.COPY, Group.OC));
    when(copier.copy("operate-live")).thenReturn(true);

    // when
    executor.run(Group.OC);

    // then: once before the cleanup and the copies, once after them
    final var order = inOrder(inspector, copier, ilm);
    order.verify(inspector).pre8Indices();
    order.verify(copier).copy("operate-live");
    order.verify(inspector).pre8Indices();
    order.verify(ilm).start();
  }

  @Test
  void shouldExitUncleanWhenAPre8IndexOfTheGroupIsLeftAfterTheCopies() throws IOException {
    // given
    classifiedAndLeftOver(classification("operate-live", 5, Action.COPY, Group.OC));
    when(copier.copy("operate-live")).thenReturn(true);

    // when
    final var result = executor.run(Group.OC);

    // then: ILM stays stopped and nothing is recorded or deleted
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.LEFTOVER_STATE.code())
        .contains("operate-live");
    verify(ilm, never()).start();
    verify(fence, never()).write(any());
    verify(fence, never()).delete();
  }

  @Test
  void shouldExitUncleanWhenAnUnreadablePre8IndexOfTheGroupIsLeftAfterTheCopies()
      throws IOException {
    // given: an index that turned red has no group in its classification
    classifiedAndLeftOver(classification("operate-red", 5, Action.BLOCKED, null));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.LEFTOVER_STATE.code())
        .contains("operate-red");
    verify(fence, never()).delete();
  }

  @Test
  void shouldExitUncleanWhenABlockedPre8IndexWithoutAGroupIsLeftInAnyRun() throws IOException {
    // given: for example a red backing index of a data stream, which has no group
    classifiedAndLeftOver(classification(".ds-stray-1", 5, Action.BLOCKED, null));

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.LEFTOVER_STATE.code())
        .contains(".ds-stray-1");
    verify(fence, never()).delete();
  }

  @Test
  void shouldExitUncleanWhenATemporaryCopyOrMarkerIsLeftAfterTheCopies() throws IOException {
    // given
    classified();
    when(inspector.markers())
        .thenReturn(new MarkerScan(Set.of(), List.of()))
        .thenReturn(new MarkerScan(Set.of("operate-marked"), List.of()));
    inGroup(Group.OC, "operate-marked");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.LEFTOVER_STATE.code())
        .contains("operate-marked");
    verify(fence, never()).delete();
  }

  @Test
  void shouldExitUncleanWhenATemporaryCopyWithoutAReadableMarkerIsLeftForTheGroup()
      throws IOException {
    // given: the marker is unreadable, so it is no interrupted copy, and it is no pre-8 index
    classified();
    when(inspector.markers())
        .thenReturn(new MarkerScan(Set.of(), List.of()))
        .thenReturn(
            new MarkerScan(Set.of(), List.of(new TmpMarked("es9-migration-tmp-operate-x", null))));
    inGroup(Group.OC, "operate-x");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    assertThat(((ModeResult.NeedsHumanUnclean) result).reason())
        .startsWith(ReasonCode.LEFTOVER_STATE.code())
        .contains("es9-migration-tmp-operate-x");
    verify(fence, never()).delete();
  }

  @Test
  void shouldIgnoreWhatIsLeftInTheOtherGroup() throws IOException {
    // given
    classifiedAndLeftOver(classification("optimize-live", 5, Action.COPY, Group.OPTIMIZE));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
  }

  @Test
  void shouldKeepTheStateDocumentWhenIlmCannotBeStartedAfterTheCopy() throws IOException {
    // given
    classified();
    when(ilm.start()).thenReturn(false);

    // when
    executor.run(Group.OC);

    // then
    verify(fence, never()).delete();
  }

  @Test
  void shouldExitUncleanWhenAnotherJobHoldsTheState() throws IOException {
    // given
    when(fence.state()).thenThrow(new SupersededException(false, "held by another job"));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isEqualTo(
            new ModeResult.NeedsHumanUnclean(ReasonCode.SUPERSEDED.with("held by another job")));
  }

  @Test
  void shouldRetryTheOwnJobWhenItIsSupersededOrTheStateIsMissing() throws IOException {
    // given
    when(fence.state()).thenThrow(new SupersededException(true, "the state is missing"));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isEqualTo(new ModeResult.Superseded(ReasonCode.SUPERSEDED.with("the state is missing")));
  }

  @Test
  void shouldTouchNothingWhileAHoldIsSet() throws IOException {
    // given
    when(fence.state())
        .thenReturn(new StateDoc("token", "job", StateDoc.RUNNING, "swap_conflict: x", Map.of()));
    classified(classification("obsolete", 5, Action.DELETE, Group.OC));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isEqualTo(
            new ModeResult.NeedsHumanUnclean(ReasonCode.HOLD_UNRESOLVED.with("swap_conflict: x")));
    verifyNoInteractions(copier, deleter, inspector);
    verify(fence, never()).write(any());
  }

  @Test
  void shouldBeDoneWhenThereIsNothingToMigrate() throws IOException {
    // given
    classified();

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    verifyNoInteractions(copier, deleter);
  }

  @Test
  void shouldCleanUpBeforeCopyingAndCopySmallestFirst() throws IOException {
    // given
    classified(
        classification("big", 1000, Action.COPY, Group.OC),
        classification("obsolete", 5, Action.DELETE, Group.OC),
        classification("small", 1, Action.COPY, Group.OC));
    when(copier.copy(anyString())).thenReturn(true);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    final var order = inOrder(deleter, copier);
    order.verify(deleter).deleteIndex("obsolete");
    order.verify(copier).copy("small");
    order.verify(copier).copy("big");
  }

  @Test
  void shouldResumeInterruptedCopiesBeforeCopyingAnythingElse() throws IOException {
    // given: "gone" lost its source mid-swap, "small" still has one next to its temporary copy
    classified(
        classification("big", 1000, Action.COPY, Group.OC),
        classification("small", 1, Action.COPY, Group.OC));
    markersGoneAfterTheCopies(
        new MarkerScan(
            Set.of(),
            List.of(tmpCopy("gone", true), tmpCopy("small", true), tmpCopy("optimize-x", false))));
    inGroup(Group.OC, "gone", "small");
    inGroup(Group.OPTIMIZE, "optimize-x");
    when(copier.copy(anyString())).thenReturn(true);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    final var order = inOrder(copier);
    order.verify(copier).copy("gone");
    order.verify(copier).copy("small");
    order.verify(copier).copy("big");
    verify(copier, never()).copy("optimize-x");
    verifyNoMoreInteractions(copier);
  }

  @Test
  void shouldResumeAnIndexWhoseCloneFinishedButStillCarriesTheMarker() throws IOException {
    // given: no temporary copy is left, only the marker on the rewritten index
    classified();
    markersGoneAfterTheCopies(new MarkerScan(Set.of("finished"), List.of()));
    inGroup(Group.OC, "finished");
    when(copier.copy("finished")).thenReturn(true);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    verify(copier).copy("finished");
  }

  @Test
  void shouldLeaveATemporaryCopyWithoutAReadableMarkerToTheCleanup() throws IOException {
    // given
    classified();
    markers(new MarkerScan(Set.of(), List.of(new TmpMarked("es9-migration-tmp-foreign", null))));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.Done());
    verifyNoInteractions(copier);
  }

  @Test
  void shouldStopWithTheReasonOfAHoldAndCopyNothingElse() throws IOException {
    // given
    classified(
        classification("first", 1, Action.COPY, Group.OC),
        classification("second", 2, Action.COPY, Group.OC));
    when(copier.copy("first")).thenThrow(new HoldException("swap_conflict: first changed"));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result).isEqualTo(new ModeResult.NeedsHumanUnclean("swap_conflict: first changed"));
    verify(copier, never()).copy("second");
  }

  @Test
  void shouldStopAtTheFirstIndexThatCannotBeVerified() throws IOException {
    // given
    classified(
        classification("small", 1, Action.COPY, Group.OC),
        classification("unstable", 2, Action.COPY, Group.OC),
        classification("big", 3, Action.COPY, Group.OC));
    when(copier.copy("small")).thenReturn(true);
    when(copier.copy("unstable")).thenReturn(false);

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isInstanceOfSatisfying(
            ModeResult.NeedsHumanUnclean.class,
            unclean ->
                assertThat(unclean.reason())
                    .startsWith(ReasonCode.COPY_NOT_VERIFIED.code())
                    .contains("unstable"));
    verify(copier, never()).copy("big");
  }

  @Test
  void shouldNotCopyAnythingWhenADataStreamIsUnknown() throws IOException {
    // given
    classified(
        classification("small", 1, Action.COPY, Group.OPTIMIZE),
        classification(".ds-mystery-1", 1, Action.SYSTEM, Group.OPTIMIZE));
    when(inspector.streamsWithPre8Backing(any())).thenReturn(Set.of("mystery"));
    when(classifier.isDeletableStream("mystery")).thenReturn(false);

    // when
    final var result = executor.run(Group.OPTIMIZE);

    // then
    assertThat(result)
        .isInstanceOfSatisfying(
            ModeResult.NeedsHumanUnclean.class,
            unclean ->
                assertThat(unclean.reason())
                    .startsWith(ReasonCode.UNKNOWN_INDEX.code())
                    .contains("mystery"));
    verify(deleter, never()).deleteDataStream(anyString());
    verifyNoInteractions(copier);
  }

  @Test
  void shouldDeleteOnlyTheIndicesOfTheGroupThatTheClassifierMarks() throws IOException {
    // given
    final var classified =
        List.of(
            classification("obsolete", 1, Action.DELETE, Group.OC),
            classification("kept", 1, Action.COPY, Group.OC),
            classification("other-group", 1, Action.DELETE, Group.OPTIMIZE));

    // when
    final var result = executor.cleanup(Group.OC, classified, Set.of());

    // then
    assertThat(result.indices()).containsExactly("obsolete");
    verify(deleter).deleteIndex("obsolete");
    verify(deleter, never()).deleteIndex("kept");
    verify(deleter, never()).deleteIndex("other-group");
    verify(inspector, never()).streamsWithPre8Backing(any());
  }

  @Test
  void shouldNotDeleteTheSourceOfAnInterruptedCopy() throws IOException {
    // given: the source is on the cleanup list, and a copy of it was left half done
    final var classified =
        List.of(
            classification("interrupted", 1, Action.DELETE, Group.OC),
            classification("obsolete", 1, Action.DELETE, Group.OC));

    // when
    final var result = executor.cleanup(Group.OC, classified, Set.of("interrupted"));

    // then
    assertThat(result.indices()).containsExactly("obsolete");
    verify(deleter, never()).deleteIndex("interrupted");
  }

  @Test
  void shouldDeleteDeletableDataStreamsAndReportTheUnknownOnesInTheOptimizeGroup()
      throws IOException {
    // given
    final var classified =
        List.of(
            classification(".ds-ilm-history-5-1", 1, Action.SYSTEM, Group.OPTIMIZE),
            classification(".ds-mystery-1", 1, Action.SYSTEM, Group.OPTIMIZE));
    when(inspector.streamsWithPre8Backing(Set.of(".ds-ilm-history-5-1", ".ds-mystery-1")))
        .thenReturn(Set.of("ilm-history-5", "mystery"));
    when(classifier.isDeletableStream("ilm-history-5")).thenReturn(true);
    when(classifier.isDeletableStream("mystery")).thenReturn(false);

    // when
    final var result = executor.cleanup(Group.OPTIMIZE, classified, Set.of());

    // then
    assertThat(result.streams()).containsExactly("ilm-history-5");
    assertThat(result.unknownStreams()).containsExactly("mystery");
    verify(deleter).deleteDataStream("ilm-history-5");
    verify(deleter, never()).deleteDataStream("mystery");
  }

  @Test
  void shouldLookForStreamsOnlyThroughTheSystemIndices() throws IOException {
    // given: a plain index to delete next to the backing index of a stream
    final var classified =
        List.of(
            classification("optimize-process-instance_v8", 1, Action.DELETE, Group.OPTIMIZE),
            classification(".ds-ilm-history-5-1", 1, Action.SYSTEM, Group.OPTIMIZE));
    when(inspector.streamsWithPre8Backing(Set.of(".ds-ilm-history-5-1"))).thenReturn(Set.of());

    // when
    executor.cleanup(Group.OPTIMIZE, classified, Set.of());

    // then
    verify(inspector).streamsWithPre8Backing(Set.of(".ds-ilm-history-5-1"));
    verify(deleter).deleteIndex("optimize-process-instance_v8");
  }

  /** The pre-8 indices the run starts with; the final scan finds none of them, they are done. */
  private void classified(final Classification... classifications) throws IOException {
    classifiedAndLeftOver(classifications);
    when(inspector.pre8Indices())
        .thenReturn(Stream.of(classifications).map(Classification::index).toList())
        .thenReturn(List.of());
  }

  /** The pre-8 indices the run starts with, which are still there for the final scan. */
  private void classifiedAndLeftOver(final Classification... classifications) throws IOException {
    when(inspector.pre8Indices())
        .thenReturn(Stream.of(classifications).map(Classification::index).toList());
    for (final var classification : classifications) {
      when(classifier.classify(classification.index())).thenReturn(classification);
    }
    when(inspector.streamsWithPre8Backing(any())).thenReturn(Set.of());
    markers(new MarkerScan(Set.of(), List.of()));
  }

  /** The markers and temporary copies the run starts with; the final scan finds none of them. */
  private void markersGoneAfterTheCopies(final MarkerScan scan) throws IOException {
    when(inspector.markers()).thenReturn(scan).thenReturn(new MarkerScan(Set.of(), List.of()));
  }

  private void markers(final MarkerScan scan) throws IOException {
    when(inspector.markers()).thenReturn(scan);
  }

  private void inGroup(final Group group, final String... indices) {
    for (final var index : indices) {
      when(classifier.groupOf(index)).thenReturn(group);
    }
  }

  private static TmpMarked tmpCopy(final String source, final boolean swapStarted) {
    return new TmpMarked(
        "es9-migration-tmp-" + source,
        new TmpCopy.Marker(source, Map.of("0", 1L), true, swapStarted));
  }

  private static Classification classification(
      final String name, final long size, final Action action, final Group group) {
    return new Classification(
        new IndexInfo(name, false, false, false, 1, size, false), action, group);
  }
}
