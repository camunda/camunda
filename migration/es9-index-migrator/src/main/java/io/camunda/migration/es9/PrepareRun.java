/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import io.camunda.migration.es9.IndexClassifier.Action;
import io.camunda.migration.es9.IndexClassifier.Classification;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The read-only part of the migration: finds what {@code migrate} has to do and what blocks it. */
@NullMarked
final class PrepareRun {

  private static final Logger LOG = LoggerFactory.getLogger(PrepareRun.class);

  /** Streams that {@code migrate} deletes; any other with a pre-8 backing index is unknown. */
  private static final Set<String> DELETABLE_STREAM_PREFIXES =
      Set.of("ilm-history-5", ".logs-deprecation.");

  private final Es9Scanner scanner;
  private final Es9StateStore stateStore;
  private final IndexClassifier classifier;

  PrepareRun(
      final Es9Scanner scanner, final Es9StateStore stateStore, final IndexClassifier classifier) {
    this.scanner = scanner;
    this.stateStore = stateStore;
    this.classifier = classifier;
  }

  ModeResult run(final Path terminationLog) throws IOException {
    final var version = scanner.serverVersion();
    if (!isAtLeast819(version)) {
      return new ModeResult.NeedsHumanUnclean(
          "blocked_preflight: Elasticsearch " + version + " is below 8.19");
    }
    final var hold = stateStore.read().map(StateDoc::hold);
    if (hold.isPresent()) {
      return new ModeResult.NeedsHumanUnclean("hold_unresolved: " + hold.get());
    }

    final var classified = scanner.pre8Indices().stream().map(classifier::classify).toList();
    classified.forEach(
        c -> LOG.info("{} {} -> {} ({})", "index", c.index().name(), c.action(), c.group()));

    final var blockers = new ArrayList<>(streamBlockers(classified));
    final var budget = scanner.shardBudget();
    blockers.addAll(PreflightChecks.blockers(classified, budget.currentShards(), budget.limit()));
    if (!blockers.isEmpty()) {
      blockers.forEach(b -> LOG.error("blocker: {}", b));
      return new ModeResult.NeedsHumanUnclean("blocked_preflight: " + String.join("; ", blockers));
    }

    final var groups =
        classified.stream()
            .map(Classification::group)
            .filter(Objects::nonNull)
            .distinct()
            .sorted()
            .toList();
    LOG.info("prepare found work for groups {}", groups);
    TerminationMessage.write(terminationLog, groups);
    return new ModeResult.Done();
  }

  private List<String> streamBlockers(final List<Classification> classified) throws IOException {
    final var pre8 =
        classified.stream()
            .filter(c -> c.action() == Action.SYSTEM)
            .map(c -> c.index().name())
            .collect(Collectors.toSet());
    return scanner.streamsWithPre8Backing(pre8).stream()
        .filter(s -> DELETABLE_STREAM_PREFIXES.stream().noneMatch(s::startsWith))
        .map(s -> "unknown_index: data stream " + s)
        .toList();
  }

  private static boolean isAtLeast819(final String version) {
    final var parts = version.split("\\.");
    final int major = Integer.parseInt(parts[0]);
    final int minor = Integer.parseInt(parts[1]);
    return major > 8 || (major == 8 && minor >= 19);
  }
}
