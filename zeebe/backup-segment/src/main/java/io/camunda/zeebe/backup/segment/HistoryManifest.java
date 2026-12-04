/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * One partition's part of a backup history: either a {@link Root} history with no parent, or a
 * {@link Fork} continuing after {@code forkIndex} from a parent history.
 *
 * <p>{@code createdAt} orders a partition's histories so broker-independent maintenance can
 * deterministically identify the active history (latest {@code createdAt}, ties broken by larger
 * {@code historyId} text). Manifests without {@code createdAt} strictly precede every dated
 * manifest.
 *
 * <p>Stored at {@link LogId#historyManifestKey(UUID)}. Unknown JSON fields are ignored on read.
 */
public sealed interface HistoryManifest {

  UUID historyId();

  int partitionId();

  Optional<Instant> createdAt();

  HistoryManifest withCreatedAt(Instant createdAt);

  HistoryManifest withoutCreatedAt();

  default byte[] toJson() {
    return ManifestCodec.writeHistory(this);
  }

  static HistoryManifest.Root root(final UUID historyId, final int partitionId) {
    return new Root(historyId, partitionId, Optional.empty());
  }

  static HistoryManifest.Fork fork(
      final UUID historyId,
      final int partitionId,
      final UUID parentHistoryId,
      final long forkIndex) {
    return new Fork(historyId, partitionId, parentHistoryId, forkIndex, Optional.empty());
  }

  /**
   * Returns the most recently created active history manifest, excluding any history superseded as
   * another manifest's {@link Fork#parentHistoryId()}. Among remaining candidates, undated
   * manifests strictly precede every dated manifest and ties break by the lexicographically larger
   * {@code historyId}.
   */
  static Optional<HistoryManifest> latest(final Collection<HistoryManifest> manifests) {
    Objects.requireNonNull(manifests, "manifests");
    final var supersededAncestors =
        manifests.stream()
            .filter(Fork.class::isInstance)
            .map(m -> ((Fork) m).parentHistoryId())
            .collect(Collectors.toSet());
    final var candidates =
        manifests.stream().filter(m -> !supersededAncestors.contains(m.historyId())).toList();
    final var pool = candidates.isEmpty() ? manifests : candidates;
    return pool.stream()
        .max(
            Comparator.comparing(
                    (final HistoryManifest m) -> m.createdAt().orElse(null),
                    Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(m -> m.historyId().toString()));
  }

  static HistoryManifest fromJson(final byte[] json) throws IOException {
    Objects.requireNonNull(json, "json");
    return ManifestCodec.readHistory(json);
  }

  /** A root history with no parent. */
  record Root(UUID historyId, int partitionId, Optional<Instant> createdAt)
      implements HistoryManifest {

    public Root {
      Objects.requireNonNull(historyId, "historyId");
      Objects.requireNonNull(createdAt, "createdAt");
      if (partitionId < 0) {
        throw new IllegalArgumentException(
            "partitionId must be non-negative, but got " + partitionId);
      }
    }

    @Override
    public Root withCreatedAt(final Instant createdAt) {
      return new Root(historyId, partitionId, Optional.of(Objects.requireNonNull(createdAt)));
    }

    @Override
    public Root withoutCreatedAt() {
      return new Root(historyId, partitionId, Optional.empty());
    }
  }

  /** A history forked from {@code parentHistoryId} at {@code forkIndex}. */
  record Fork(
      UUID historyId,
      int partitionId,
      UUID parentHistoryId,
      long forkIndex,
      Optional<Instant> createdAt)
      implements HistoryManifest {

    public Fork {
      Objects.requireNonNull(historyId, "historyId");
      Objects.requireNonNull(parentHistoryId, "parentHistoryId");
      Objects.requireNonNull(createdAt, "createdAt");
      if (partitionId < 0) {
        throw new IllegalArgumentException(
            "partitionId must be non-negative, but got " + partitionId);
      }
      if (forkIndex < 0) {
        throw new IllegalArgumentException("forkIndex must be non-negative, but got " + forkIndex);
      }
      if (historyId.equals(parentHistoryId)) {
        throw new IllegalArgumentException("History " + historyId + " cannot be its own parent");
      }
    }

    @Override
    public Fork withCreatedAt(final Instant createdAt) {
      return new Fork(
          historyId,
          partitionId,
          parentHistoryId,
          forkIndex,
          Optional.of(Objects.requireNonNull(createdAt)));
    }

    @Override
    public Fork withoutCreatedAt() {
      return new Fork(historyId, partitionId, parentHistoryId, forkIndex, Optional.empty());
    }
  }
}
