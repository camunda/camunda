/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.classify.IndexClassifier.Classification;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.model.TmpCopy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.NullMarked;

/** The conditions under which {@code prepare} exits 20 because a migration could not succeed. */
@NullMarked
public final class PreflightChecks {

  public static final String TMP_PREFIX = "es9-migration-tmp-";
  public static final int MAX_INDEX_NAME_BYTES = 255;

  /**
   * Shards kept free of the limit for what is created while the copy runs, such as the dated
   * indices of the archiver.
   */
  public static final int SHARD_MARGIN = 50;

  private PreflightChecks() {}

  /** Whether the server is older than 8.19, the first version that {@code migrate} supports. */
  public static boolean isBelow819(final String version) {
    final var parts = version.split("\\.");
    final int major = Integer.parseInt(parts[0]);
    final int minor = Integer.parseInt(parts[1]);
    return major < 8 || (major == 8 && minor < 19);
  }

  /**
   * @param currentShards active, initializing and unassigned shards of open indices
   * @param shardLimit {@code max_shards_per_node} times the non-frozen data nodes
   * @param recoveryCloneShards the most shards that finishing an interrupted swap adds, 0 if none
   * @param recoveredSources the sources that finishing an interrupted swap replaces with the copy
   *     it already has, so that they are not copied again
   * @return one reason per blocker; empty when the migration may go ahead
   */
  public static List<String> blockers(
      final List<Classification> classified,
      final int currentShards,
      final int shardLimit,
      final int recoveryCloneShards,
      final Set<String> recoveredSources) {
    final var blockers = new ArrayList<String>();
    for (final var c : classified) {
      final var name = c.index().name();
      if (c.index().closed()) {
        blockers.add(ReasonCode.CLOSED_INDEX.with(name));
      } else if (c.index().unreadable()) {
        blockers.add(
            ReasonCode.UNKNOWN_INDEX.with(
                name + " is unreadable, a primary shard is not allocated"));
      } else if (c.action() == Action.BLOCKED) {
        blockers.add(ReasonCode.UNKNOWN_INDEX.with(name));
      }
      temporaryNameBlocker(c).ifPresent(blockers::add);
    }
    shardBudgetBlocker(classified, currentShards, shardLimit, recoveryCloneShards, recoveredSources)
        .ifPresent(blockers::add);
    return blockers;
  }

  /**
   * The states that {@code migrate} would turn into a HOLD. A HOLD is set only after an outage, so
   * {@code prepare} reports them as blockers instead, with the reason {@code migrate} would use.
   */
  public static List<String> tmpBlockers(final List<TmpCopy> copies) {
    final var blockers = new ArrayList<String>();
    for (final var copy : copies) {
      final var source = copy.source();
      final var name = copy.marker().sourceName();
      if (!copy.marker().swapStarted() && !source.exists()) {
        blockers.add(
            ReasonCode.UNRECOVERABLE_SWAP.with(
                name + " is missing next to its copy " + copy.tmpName()));
      } else if (copy.marker().swapStarted() && source.exists()) {
        if (source.pre8() && source.changedSinceBaselines()) {
          blockers.add(
              ReasonCode.SWAP_CONFLICT.with(name + " changed since its copy " + copy.tmpName()));
        } else if (!source.pre8() && !source.carriesMarker() && source.nonEmpty()) {
          blockers.add(
              ReasonCode.FRESH_NONEMPTY_INDEX.with(
                  name + " is a new non-empty index next to its copy " + copy.tmpName()));
        }
      }
    }
    return blockers;
  }

  /** Only a copied index gets a temporary copy, and its name must still be a valid index name. */
  private static Optional<String> temporaryNameBlocker(final Classification classified) {
    final var name = classified.index().name();
    final var tooLong =
        (TMP_PREFIX + name).getBytes(StandardCharsets.UTF_8).length > MAX_INDEX_NAME_BYTES;
    return classified.action() == Action.COPY && tooLong
        ? Optional.of(
            ReasonCode.TEMPORARY_NAME_TOO_LONG.with(
                name + " would give a temporary copy name over 255 bytes"))
        : Optional.empty();
  }

  /**
   * The copy is sequential, so the peak is the largest single index on top of what is left after
   * {@code migrate} has deleted its share. Finishing an interrupted swap comes first and clones the
   * temporary copy while the deletes have not run yet. When nothing to copy or clone there is no
   * shard budget blocker.
   */
  private static Optional<String> shardBudgetBlocker(
      final List<Classification> classified,
      final int currentShards,
      final int shardLimit,
      final int recoveryCloneShards,
      final Set<String> recoveredSources) {
    final int freed =
        classified.stream()
            .filter(c -> c.action() == Action.DELETE)
            .mapToInt(c -> c.index().totalShards())
            .sum();
    final int largestCopyShards =
        classified.stream()
            .filter(c -> c.action() == Action.COPY)
            .filter(c -> !recoveredSources.contains(c.index().name()))
            .mapToInt(c -> c.index().totalShards())
            .max()
            .orElse(0);
    final int peakWhileCopying =
        largestCopyShards == 0 ? 0 : currentShards - freed + largestCopyShards;
    final int peakWhileCloning = recoveryCloneShards == 0 ? 0 : currentShards + recoveryCloneShards;
    final int peak = Math.max(peakWhileCopying, peakWhileCloning);
    return peak > 0 && peak > shardLimit - SHARD_MARGIN
        ? Optional.of(
            ReasonCode.SHARD_BUDGET_EXCEEDED.with(
                "the copy would need %d shards, above the limit %d minus the margin %d"
                    .formatted(peak, shardLimit, SHARD_MARGIN)))
        : Optional.empty();
  }
}
