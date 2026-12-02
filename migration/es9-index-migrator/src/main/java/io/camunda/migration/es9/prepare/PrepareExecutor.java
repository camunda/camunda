/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.prepare;

import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.command.TerminationMessage;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ClusterInspector.MarkerScan;
import io.camunda.migration.es9.es.StateDoc;
import io.camunda.migration.es9.es.StateStore;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The read-only part of the migration: finds what {@code migrate} has to do and what blocks it. */
@NullMarked
public final class PrepareExecutor {

  private static final Logger LOG = LoggerFactory.getLogger(PrepareExecutor.class);

  /** Streams that {@code migrate} deletes; any other with a pre-8 backing index is unknown. */
  private static final Set<String> DELETABLE_STREAM_PREFIXES =
      Set.of("ilm-history-5", ".logs-deprecation.");

  private final ClusterInspector inspector;
  private final StateStore stateStore;
  private final IndexClassifier classifier;

  public PrepareExecutor(
      final ClusterInspector inspector,
      final StateStore stateStore,
      final IndexClassifier classifier) {
    this.inspector = inspector;
    this.stateStore = stateStore;
    this.classifier = classifier;
  }

  public ModeResult run(final Path terminationLog) throws IOException {
    final var notReady = checkClusterIsReady();
    if (notReady.isPresent()) {
      return notReady.get();
    }

    final var classified = classifyPre8Indices();
    final var markers = inspector.markers();
    final var blockers = findBlockers(classified, inspectCopies(markers));
    if (!blockers.isEmpty()) {
      blockers.forEach(b -> LOG.error("blocker: {}", b));
      return new ModeResult.NeedsHumanUnclean(
          ReasonCode.BLOCKED_PREFLIGHT.with(String.join("; ", blockers)));
    }

    final var groups = groupsWithWork(classified, markers);
    LOG.info("prepare found work for groups {}", groups);
    TerminationMessage.write(terminationLog, List.copyOf(groups));
    return new ModeResult.Done();
  }

  /** The reason to stop when the Elasticsearch version is too old or a HOLD is set. */
  private Optional<ModeResult> checkClusterIsReady() throws IOException {
    final var version = inspector.serverVersion();
    LOG.info("Elasticsearch version {}", version);
    if (isBelow819(version)) {
      return Optional.of(
          new ModeResult.NeedsHumanUnclean(
              ReasonCode.BLOCKED_PREFLIGHT.with("Elasticsearch " + version + " is below 8.19")));
    }
    final var hold = stateStore.read().map(StateDoc::hold);
    LOG.debug("state document hold: {}", hold);
    return hold.map(h -> new ModeResult.NeedsHumanUnclean(ReasonCode.HOLD_UNRESOLVED.with(h)));
  }

  private List<Classification> classifyPre8Indices() throws IOException {
    final var classified = inspector.pre8Indices().stream().map(classifier::classify).toList();
    classified.forEach(
        c -> LOG.debug("index {} -> {} ({})", c.index().name(), c.action(), c.group()));
    LOG.info(
        "found {} pre-8 indices: {}",
        classified.size(),
        classified.stream()
            .collect(
                Collectors.groupingBy(
                    Classification::action, TreeMap::new, Collectors.counting())));
    return classified;
  }

  /** The temporary copies that carry a readable marker, each with the state of its source. */
  private List<TmpCopy> inspectCopies(final MarkerScan markers) throws IOException {
    LOG.info("found {} temporary copies", markers.copies().size());
    markers.copies().forEach(c -> LOG.debug("found temporary copy {}", c.name()));
    final var copies = new ArrayList<TmpCopy>();
    for (final var tmp : markers.copies()) {
      final var marker = tmp.marker();
      if (marker == null) {
        LOG.warn("temporary copy {} has no readable marker", tmp.name());
        continue;
      }
      copies.add(
          new TmpCopy(
              tmp.name(), marker, inspector.inspectSource(marker, markers.markedIndices())));
    }
    return copies;
  }

  private List<String> findBlockers(
      final List<Classification> classified, final List<TmpCopy> copies) throws IOException {
    final var blockers = new ArrayList<>(streamBlockers(classified));
    blockers.addAll(PreflightChecks.tmpBlockers(copies));
    blockers.addAll(unusableCopyBlockers(copies));
    final var budget = inspector.shardBudget();
    LOG.info("shards in use {} of a limit of {}", budget.currentShards(), budget.limit());
    blockers.addAll(
        PreflightChecks.blockers(
            classified,
            budget.currentShards(),
            budget.limit(),
            recoveryCloneShards(copies),
            recoveredSources(copies)));
    return blockers;
  }

  /** Finishing an interrupted swap clones the copy, which a closed or red copy cannot be. */
  private List<String> unusableCopyBlockers(final List<TmpCopy> copies) throws IOException {
    final var blockers = new ArrayList<String>();
    for (final var copy : copies) {
      if (needsClone(copy) && inspector.isClosedOrUnreadable(copy.tmpName())) {
        blockers.add(
            ReasonCode.UNRECOVERABLE_SWAP.with(
                copy.tmpName() + " is closed or unreadable, so it cannot be cloned"));
      }
    }
    return blockers;
  }

  /**
   * Finishing an interrupted swap clones the copy when the source is gone, when it is unchanged and
   * still there, and when it was recreated empty. {@code migrate} deletes the source that is there
   * first.
   */
  private static boolean needsClone(final TmpCopy copy) {
    final var source = copy.source();
    return copy.marker().swapStarted()
        && (!source.exists() || source.pre8() || (!source.carriesMarker() && !source.nonEmpty()));
  }

  /**
   * The most shards that finishing an interrupted swap adds: the clone of the copy, less the source
   * that it replaces.
   */
  private int recoveryCloneShards(final List<TmpCopy> copies) throws IOException {
    int most = 0;
    for (final var copy : copies) {
      if (needsClone(copy)) {
        final int replaced =
            copy.source().exists() ? inspector.totalShards(copy.marker().sourceName()) : 0;
        most = Math.max(most, inspector.totalShards(copy.tmpName()) - replaced);
      }
    }
    return most;
  }

  /** The pre-8 sources that finishing an interrupted swap replaces: no new copy of them is made. */
  private static Set<String> recoveredSources(final List<TmpCopy> copies) {
    return copies.stream()
        .filter(c -> needsClone(c) && c.source().pre8())
        .map(c -> c.marker().sourceName())
        .collect(Collectors.toSet());
  }

  private Set<Group> groupsWithWork(final List<Classification> classified, final MarkerScan markers)
      throws IOException {
    final var groups = new TreeSet<Group>();
    classified.stream().map(Classification::group).filter(Objects::nonNull).forEach(groups::add);
    markers.copies().stream()
        .map(t -> classifier.groupOf(t.name().substring(PreflightChecks.TMP_PREFIX.length())))
        .filter(Objects::nonNull)
        .forEach(groups::add);
    markers.markedIndices().stream()
        .map(classifier::groupOf)
        .filter(Objects::nonNull)
        .forEach(groups::add);
    if (inspector.systemFeaturesNeedMigration()) {
      LOG.info("system features still need a migration");
      groups.add(Group.OPTIMIZE);
    }
    return groups;
  }

  private List<String> streamBlockers(final List<Classification> classified) throws IOException {
    final var pre8 =
        classified.stream()
            .filter(c -> c.action() == Action.SYSTEM)
            .map(c -> c.index().name())
            .collect(Collectors.toSet());
    return inspector.streamsWithPre8Backing(pre8).stream()
        .filter(s -> DELETABLE_STREAM_PREFIXES.stream().noneMatch(s::startsWith))
        .map(s -> ReasonCode.UNKNOWN_INDEX.with("data stream " + s))
        .toList();
  }

  private static boolean isBelow819(final String version) {
    final var parts = version.split("\\.");
    final int major = Integer.parseInt(parts[0]);
    final int minor = Integer.parseInt(parts[1]);
    return major < 8 || (major == 8 && minor < 19);
  }
}
