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
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.NullMarked;

/** The conditions under which {@code prepare} exits 20 because a migration could not succeed. */
@NullMarked
public final class PreflightChecks {

  public static final int MAX_INDEX_NAME_BYTES = 255;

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
   * @param requiredFreeShards shards that must be free below the limit, 0 to skip the check
   * @return one reason per blocker; empty when the migration may go ahead
   */
  public static List<String> blockers(
      final List<Classification> classified,
      final int currentShards,
      final int shardLimit,
      final int requiredFreeShards) {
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
    final int free = shardLimit - currentShards;
    if (requiredFreeShards > 0 && free < requiredFreeShards) {
      blockers.add(
          ReasonCode.SHARD_BUDGET_EXCEEDED.with(
              "%d shards are free of the limit %d, %d are required"
                  .formatted(free, shardLimit, requiredFreeShards)));
    }
    return blockers;
  }

  /**
   * The states that {@code migrate} would turn into a HOLD. A HOLD is set only after an outage, so
   * {@code prepare} reports them as blockers instead, with the reason {@code migrate} would use.
   */
  public static List<String> tmpBlockers(final List<TmpCopy> copies) {
    final var blockers = new ArrayList<String>();
    for (final var copy : copies) {
      final var name = copy.marker().sourceName();
      final var reason = Resume.of(copy.marker(), true, copy.source()).holdReason();
      if (reason == null) {
        continue;
      }
      blockers.add(reason.with(Resume.holdDetail(reason, name, copy.tmpName())));
    }
    return blockers;
  }

  /**
   * A temporary copy without a readable marker is deleted only when its source is a pre-8 index
   * that is copied again. Otherwise, it may hold the only copy of the data. This needs a human to
   * decide.
   *
   * @param markerlessCopies the names of the temporary copies without a readable marker
   * @param sourcesToCopy the names of the pre-8 indices that are copied
   */
  public static List<String> markerlessCopyBlockers(
      final Collection<String> markerlessCopies, final Set<String> sourcesToCopy) {
    return markerlessCopies.stream()
        .filter(tmpName -> !sourcesToCopy.contains(TmpCopy.sourceName(tmpName)))
        .map(
            tmpName ->
                ReasonCode.UNKNOWN_INDEX.with(
                    tmpName
                        + " has no readable marker and its source is not a pre-8 index to copy"))
        .toList();
  }

  /** Only a copied index gets a temporary copy, and its name must still be a valid index name. */
  private static Optional<String> temporaryNameBlocker(final Classification classified) {
    final var name = classified.index().name();
    final var tooLong =
        TmpCopy.tmpName(name).getBytes(StandardCharsets.UTF_8).length > MAX_INDEX_NAME_BYTES;
    return classified.action() == Action.COPY && tooLong
        ? Optional.of(
            ReasonCode.TEMPORARY_NAME_TOO_LONG.with(
                name + " would give a temporary copy name over 255 bytes"))
        : Optional.empty();
  }
}
