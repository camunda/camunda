/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The resolved ancestor chain of backup histories leading to a journal index on one partition,
 * ordered oldest first.
 */
public record HistoryLineage(List<Stretch> stretches) {

  public HistoryLineage {
    Objects.requireNonNull(stretches, "stretches");
    stretches = List.copyOf(stretches);
  }

  /**
   * Resolves the ordered stretches, oldest first, covering journal indices up to {@code
   * throughIndex} in {@code historyId}.
   *
   * <p>Forks beginning strictly after {@code throughIndex} are omitted; ancestor stretches end at
   * their child's fork index. A fork whose {@code forkIndex == throughIndex} is retained as an
   * empty stretch {@code (throughIndex, throughIndex]} so snapshots taken at a fork index remain on
   * the lineage even across repeated forks with no entries in between.
   */
  public static HistoryLineage resolve(
      final UUID historyId,
      final int partitionId,
      final long throughIndex,
      final ManifestLoader loader)
      throws IOException {
    Objects.requireNonNull(historyId, "historyId");
    Objects.requireNonNull(loader, "loader");
    if (partitionId < 0) {
      throw new IllegalArgumentException(
          "partitionId must be non-negative, but got " + partitionId);
    }
    if (throughIndex < 0) {
      throw new IllegalArgumentException(
          "throughIndex must be non-negative, but got " + throughIndex);
    }

    final var path = new ArrayList<Stretch>();
    final var seen = new HashSet<UUID>();
    UUID current = historyId;
    long through = throughIndex;
    while (current != null) {
      if (!seen.add(current)) {
        throw new IOException(
            "Cyclic history lineage: history " + current + " is its own ancestor");
      }
      final var manifest = loadVerified(loader, current, partitionId);
      switch (manifest) {
        case HistoryManifest.Root ignored -> {
          path.add(new Stretch(current, 0L, through));
          current = null;
        }
        case HistoryManifest.Fork fork -> {
          if (through >= fork.forkIndex()) {
            path.add(new Stretch(current, fork.forkIndex(), through));
          }
          through = Math.min(through, fork.forkIndex());
          current = fork.parentHistoryId();
        }
      }
    }
    Collections.reverse(path);
    return new HistoryLineage(path);
  }

  private static HistoryManifest loadVerified(
      final ManifestLoader loader, final UUID historyId, final int partitionId) throws IOException {
    final var manifest = loader.load(historyId, partitionId);
    if (manifest == null) {
      throw new IOException(
          "Missing history manifest for history %s partition %d".formatted(historyId, partitionId));
    }
    if (!historyId.equals(manifest.historyId()) || manifest.partitionId() != partitionId) {
      throw new IOException(
          "Expected history manifest for (%s, partition %d), but got (%s, partition %d)"
              .formatted(historyId, partitionId, manifest.historyId(), manifest.partitionId()));
    }
    return manifest;
  }

  /** Loads one partition's manifest for a given history, or returns {@code null} if absent. */
  @FunctionalInterface
  public interface ManifestLoader {
    @Nullable HistoryManifest load(UUID historyId, int partitionId) throws IOException;
  }

  /** The journal index range {@code (afterIndex, throughIndex]} contributed by one history. */
  public record Stretch(UUID historyId, long afterIndex, long throughIndex) {
    public Stretch {
      Objects.requireNonNull(historyId, "historyId");
      if (afterIndex < 0 || throughIndex < afterIndex) {
        throw new IllegalArgumentException(
            "Invalid lineage stretch (%d, %d]".formatted(afterIndex, throughIndex));
      }
    }
  }
}
