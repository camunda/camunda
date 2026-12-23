/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ClusterInspector.TmpMarked;
import io.camunda.migration.es9.es.Fence;
import io.camunda.migration.es9.es.IlmControl;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.SupersededException;
import io.camunda.migration.es9.es.SystemFeatureMigrator;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.IndexInfo;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Rewrites the pre-8 indices of one group: deletes what needs no copy, copies the rest. */
@NullMarked
public final class MigrateExecutor {

  private static final Logger LOG = LoggerFactory.getLogger(MigrateExecutor.class);

  private final ClusterInspector inspector;
  private final IndexDeleter deleter;
  private final IndexClassifier classifier;
  private final IndexCopier copier;
  private final Fence fence;
  private final Quiescence quiescence;
  private final IlmControl ilm;
  private final SystemFeatureMigrator systemFeatures;

  public MigrateExecutor(
      final ClusterInspector inspector,
      final IndexDeleter deleter,
      final IndexClassifier classifier,
      final IndexCopier copier,
      final Fence fence,
      final Quiescence quiescence,
      final IlmControl ilm,
      final SystemFeatureMigrator systemFeatures) {
    this.inspector = inspector;
    this.deleter = deleter;
    this.classifier = classifier;
    this.copier = copier;
    this.fence = fence;
    this.quiescence = quiescence;
    this.ilm = ilm;
    this.systemFeatures = systemFeatures;
  }

  public ModeResult run(final Group group) throws IOException {
    try {
      return migrate(group);
    } catch (final HoldException e) {
      return new ModeResult.NeedsHumanUnclean(e.reason());
    } catch (final SupersededException e) {
      LOG.warn("stopping, this pod no longer holds the state: {}", e.reason());
      return e.sameJobOrMissing()
          ? new ModeResult.Superseded(ReasonCode.SUPERSEDED.with(e.reason()))
          : new ModeResult.NeedsHumanUnclean(ReasonCode.SUPERSEDED.with(e.reason()));
    }
  }

  private ModeResult migrate(final Group group) throws IOException {
    final var hold = fence.state().hold();
    if (hold != null) {
      LOG.error(
          "a HOLD is set, it has to be cleared manually before anything is migrated: {}", hold);
      return new ModeResult.NeedsHumanUnclean(ReasonCode.HOLD_UNRESOLVED.with(hold));
    }
    final var busy = quiescence.await();
    if (busy.isPresent()) {
      return giveUpBeforeAnyChange(group, ReasonCode.QUIESCENCE_TIMEOUT.with(busy.get()));
    }
    if (group == Group.OC) {
      final var abort = stopIlmOrAbort(group);
      if (abort.isPresent()) {
        return abort.get();
      }
    }
    final var classified = classify();
    final var interrupted = interrupted(group);
    final var cleanupResult = cleanup(group, classified, interrupted);
    if (!cleanupResult.unknownStreams().isEmpty()) {
      final var streams = String.join(", ", cleanupResult.unknownStreams());
      return new ModeResult.NeedsHumanUnclean(
          ReasonCode.UNKNOWN_INDEX.with("data stream " + streams));
    }
    for (final var index : toCopy(group, classified, interrupted)) {
      if (!copier.copy(index)) {
        return new ModeResult.NeedsHumanUnclean(
            ReasonCode.COPY_NOT_VERIFIED.with(
                index + " could not be verified after the allowed attempts to copy it"));
      }
    }
    if (group == Group.OPTIMIZE) {
      final var failure = migrateSystemFeaturesOrAbort();
      if (failure.isPresent()) {
        return failure.get();
      }
    }
    final var leftover = scanForLeftoversOrAbort(group);
    if (leftover.isPresent()) {
      return leftover.get();
    }
    if (group == Group.OC && !ilm.start()) {
      final var reason = ReasonCode.ILM_NOT_STARTED.with("the copy is done, but ILM is stopped");
      fence.write(doc -> doc.withOutcome("failed:" + reason));
      return new ModeResult.NeedsHumanUnclean(reason);
    }
    // a leftover document is stale by its job, so a failed delete does not fail the run
    fence.delete();
    return new ModeResult.Done();
  }

  /**
   * Scans the cluster once more for what the run was meant to leave nothing of: a pre-8 index of
   * the group or a blocked one, a temporary copy or a marker.
   *
   * @return empty when nothing is left, else the result the run ends with. The state is not clean
   *     then.
   */
  private Optional<ModeResult> scanForLeftoversOrAbort(final Group group) throws IOException {
    final var leftovers = new TreeSet<String>();
    // a blocked index, for example an unreadable one such as a red backing index of a data stream,
    // has no group, but ES 9 would refuse to start on it all the same, so it ends any run
    classify().stream()
        .filter(c -> c.group() == group || c.action() == Action.BLOCKED)
        .forEach(c -> leftovers.add(c.index().name()));
    leftovers.addAll(unfinishedCopies(group));
    if (leftovers.isEmpty()) {
      return Optional.empty();
    }
    LOG.error("group {} still has {}", group.id(), leftovers);
    return Optional.of(
        new ModeResult.NeedsHumanUnclean(
            ReasonCode.LEFTOVER_STATE.with("the group still has " + leftovers)));
  }

  /**
   * The copies that an earlier run left unfinished: the interrupted ones, and every temporary copy
   * of the group's indices, whatever its marker says. Such a copy may hold the only copy of the
   * data, and the scan of the pre-8 indices does not see it, because it is an ES 8 index.
   */
  private SortedSet<String> unfinishedCopies(final Group group) throws IOException {
    final var names = interrupted(group);
    for (final var copy : inspector.markers().copies()) {
      if (classifier.groupOf(TmpCopy.sourceName(copy.name())) == group) {
        names.add(copy.name());
      }
    }
    return names;
  }

  /**
   * Migrates the system indices.
   *
   * @return empty when nothing is left to migrate, else the result the run ends with. The state is
   *     not clean then, because the indices of the group are already copied.
   */
  private Optional<ModeResult> migrateSystemFeaturesOrAbort() throws IOException {
    return switch (systemFeatures.migrate()) {
      case DONE -> Optional.empty();
      case ERROR ->
          Optional.of(
              new ModeResult.NeedsHumanUnclean(
                  ReasonCode.SYSTEM_FEATURES_ERROR.with(
                      "the migration of the system features failed")));
      case TIMEOUT ->
          Optional.of(
              new ModeResult.NeedsHumanUnclean(
                  ReasonCode.SYSTEM_FEATURES_TIMEOUT.with(
                      "the migration of the system features did not finish in time")));
    };
  }

  /**
   * The result of a run that gave up before it changed anything. The state is clean, and the apps
   * may start, only if an earlier run left nothing behind that they must not meet:
   *
   * <ul>
   *   <li>an unfinished copy: its temporary copy can be the only copy of an index whose source is
   *       gone, and an app that starts then can create an empty index under the source's name;
   *   <li>stopped ILM, in the oc group: an earlier pod may have stopped it and died;
   *   <li>a running, failed or unreadable migration of the system indices, in the optimize group.
   * </ul>
   */
  private ModeResult giveUpBeforeAnyChange(final Group group, final String reason)
      throws IOException {
    final var unfinished = unfinishedCopies(group);
    if (!unfinished.isEmpty()) {
      return new ModeResult.NeedsHumanUnclean(
          reason + ", and an earlier run left unfinished copies of " + unfinished);
    }
    if (group == Group.OC && !ilm.start()) {
      return new ModeResult.NeedsHumanUnclean(
          ReasonCode.ILM_NOT_STARTED.with(reason + ", and ILM could not be started again"));
    }
    if (group == Group.OPTIMIZE && systemFeatures.isUnfinished()) {
      return new ModeResult.NeedsHumanUnclean(
          reason + ", and a migration of the system features is running, failed or unreadable");
    }
    return new ModeResult.NeedsHumanClean(reason);
  }

  /**
   * Stops ILM, so that it cannot delete an index in the middle of its copy. If ILM does not stop in
   * time, it is started again, so that the cluster is not left in a state where ILM is stopped. If
   * an earlier run left an interrupted copy, ILM is not started.
   *
   * @return empty when ILM is stopped, else the result the run ends with.
   */
  private Optional<ModeResult> stopIlmOrAbort(final Group group) throws IOException {
    if (ilm.stop()) {
      return Optional.empty();
    }
    final var unfinished = unfinishedCopies(group);
    if (!unfinished.isEmpty()) {
      return Optional.of(
          new ModeResult.NeedsHumanUnclean(
              ReasonCode.ILM_NOT_STOPPED.with(
                  "ILM did not reach STOPPED in time, and an earlier run left unfinished copies of "
                      + unfinished)));
    }
    if (ilm.start()) {
      return Optional.of(
          new ModeResult.NeedsHumanClean(
              ReasonCode.ILM_NOT_STOPPED.with("ILM did not reach STOPPED in time")));
    }
    return Optional.of(
        new ModeResult.NeedsHumanUnclean(
            ReasonCode.ILM_NOT_STARTED.with("ILM did not stop in time and could not be started")));
  }

  /**
   * The interrupted indices of the group first, then the ones not started. An interrupted index may
   * have lost its source, which makes its temporary copy the only copy of the data, so it comes
   * before anything that takes time.
   */
  private List<String> toCopy(
      final Group group,
      final List<Classification> classified,
      final SortedSet<String> interrupted) {
    final var ordered = new ArrayList<>(interrupted);
    copyOrder(group, classified).stream()
        .filter(i -> !interrupted.contains(i))
        .forEach(ordered::add);
    return ordered;
  }

  /**
   * The indices of the group that an earlier run left half done: the source of a temporary copy,
   * and an index that still carries the marker of a finished clone. A temporary copy without a
   * readable marker is not ours to continue, so it is left out.
   */
  SortedSet<String> interrupted(final Group group) throws IOException {
    final var markers = inspector.markers();
    final var names = new TreeSet<>(markers.markedIndices());
    markers.copies().stream()
        .map(TmpMarked::marker)
        .filter(Objects::nonNull)
        .forEach(marker -> names.add(marker.sourceName()));
    names.removeIf(name -> classifier.groupOf(name) != group);
    return names;
  }

  /** The indices to copy in the group, smallest on disk first, so the cheap ones are done early. */
  static List<String> copyOrder(final Group group, final List<Classification> classified) {
    return classified.stream()
        .filter(c -> c.action() == Action.COPY && c.group() == group)
        .map(Classification::index)
        .sorted(Comparator.comparingLong(IndexInfo::sizeBytes).thenComparing(IndexInfo::name))
        .map(IndexInfo::name)
        .toList();
  }

  List<Classification> classify() throws IOException {
    return inspector.pre8Indices().stream().map(classifier::classify).toList();
  }

  /**
   * Deletes the pre-8 indices that the classifier marks for deletion in the group and, in the
   * optimize group, the old data streams. Only pre-8 indices are ever listed, so a post-8 index is
   * never touched, and nothing is deleted that the classifier does not mark.
   */
  CleanupResult cleanup(
      final Group group, final List<Classification> classified, final Set<String> interrupted)
      throws IOException {
    final var indices = new ArrayList<String>();
    for (final var c : classified) {
      // the source of an interrupted copy is not ours to delete here
      if (c.action() == Action.DELETE
          && c.group() == group
          && !interrupted.contains(c.index().name())) {
        deleter.deleteIndex(c.index().name());
        indices.add(c.index().name());
      }
    }

    final var streams = new ArrayList<String>();
    final var unknownStreams = new TreeSet<String>();
    if (group == Group.OPTIMIZE) {
      final var backing =
          classified.stream()
              .filter(c -> c.action() == Action.SYSTEM)
              .map(c -> c.index().name())
              .collect(Collectors.toSet());
      for (final var stream : new TreeSet<>(inspector.streamsWithPre8Backing(backing))) {
        if (classifier.isDeletableStream(stream)) {
          deleter.deleteDataStream(stream);
          streams.add(stream);
        } else {
          LOG.error("data stream {} has a pre-8 backing index and no rule covers it", stream);
          unknownStreams.add(stream);
        }
      }
    }
    LOG.info(
        "cleanup of group {} deleted indices {} and data streams {}, left unknown streams {}",
        group.id(),
        indices,
        streams,
        unknownStreams);
    return new CleanupResult(indices, streams, unknownStreams);
  }

  /** What {@link #cleanup} did: names it deleted and the streams it left alone as unknown. */
  record CleanupResult(List<String> indices, List<String> streams, Set<String> unknownStreams) {}
}
