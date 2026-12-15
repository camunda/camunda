/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Tracks the last uploaded Raft log position for a single partition outside RocksDB so replicas cap
 * log compaction by uploaded entries without embedding store-relative operational state inside
 * RocksDB snapshots.
 */
public interface UploadProgress {

  long NO_CLEAR_POSITION = -1L;

  /** Returns the last recorded position, including unverified progress loaded from disk. */
  Optional<UploadedPosition> current();

  /**
   * Returns only progress confirmed by the current leader. Use this for compaction, replication and
   * backups; {@link #current()} is only a hint.
   */
  Optional<UploadedPosition> verified();

  /**
   * Fence prior writers and keep their cursor as a lookup hint. Reads also check {@code
   * stillCurrent} because Raft can advance its term without a role change or broadcast.
   */
  void beginTerm(BooleanSupplier stillCurrent);

  /** Identifies the leadership allowed to persist upload results. */
  long generation();

  /**
   * Returns the position of the latest {@code CLEAR_STATE} command this progress was recorded
   * after, or {@code -1} if none. Progress is only trustworthy if this is at least the cleared
   * position stored in the partition state. Call it before {@link #current()} so the returned
   * position never belongs to a clear newer than the returned progress.
   */
  long clearedAtPosition();

  /**
   * Advances stored progress monotonically within the same {@code historyId}.
   *
   * <p>If no progress is stored yet, {@code progress} is accepted. If progress is already stored,
   * updates with a mismatched {@code historyId}, an {@code index <= current.index}, or a regressed
   * explicit {@code position} are ignored as defense in depth. When advancing across non-record
   * Raft entries ({@code progress.position().isEmpty()}), any previously covered record position is
   * preserved.
   *
   * @return {@code true} if the stored progress changed, {@code false} if ignored
   */
  boolean advance(UploadedPosition progress);

  /**
   * Unconditionally replaces the stored progress (for example when a leader switches to a newly
   * forked backup history), keeping the current {@link #clearedAtPosition()}.
   */
  void reset(UploadedPosition progress);

  /**
   * Drops stored progress and raises {@link #clearedAtPosition()} to {@code clearPosition}. No-op
   * if {@link #clearedAtPosition()} is already at least {@code clearPosition}, so replaying a clear
   * never wipes progress recorded after it.
   */
  void clearAt(long clearPosition);

  /**
   * Applies progress replicated from the leader together with the leader's {@code
   * clearedAtPosition}. Ignored if older than the local {@link #clearedAtPosition()}; replaces the
   * local progress if unverified, newer or on a different {@code historyId}; otherwise {@link
   * #advance advances} monotonically.
   */
  void applyReplicated(UploadedPosition progress, long clearedAtPosition);

  /**
   * Like {@link #advance}, but only if {@link #clearedAtPosition()} still equals {@code
   * expectedClearedAtPosition}, so progress uploaded before a concurrent {@link #clearAt} is never
   * recorded after it. The leadership generation must also still match. Implementations must check
   * and update atomically.
   *
   * @return {@code true} if the stored progress changed, {@code false} if ignored or cleared since
   */
  boolean advanceIfClearedAt(
      UploadedPosition progress, long expectedClearedAtPosition, long generation);

  /**
   * Like {@link #reset}, but only if {@link #clearedAtPosition()} still equals {@code
   * expectedClearedAtPosition}, so progress uploaded before a concurrent {@link #clearAt} is never
   * recorded after it. The leadership generation must also still match. Implementations must check
   * and update atomically.
   *
   * @return {@code true} if the stored progress was replaced, {@code false} if cleared since
   */
  boolean resetIfClearedAt(
      UploadedPosition progress, long expectedClearedAtPosition, long generation);

  /**
   * Drops stored progress of another history than {@code activeHistoryId} while keeping {@link
   * #clearedAtPosition()}, but only if that still equals {@code expectedClearedAtPosition}. Such
   * progress does not cover the active history, so it must not cap log compaction. Implementations
   * must check and update atomically.
   *
   * @return {@code true} if the stored progress was dropped
   */
  boolean clearIfMismatchedHistoryAndClearedAt(
      String activeHistoryId, long expectedClearedAtPosition, long generation);

  /** Returns a no-op {@link UploadProgress} that is always empty. */
  static UploadProgress empty() {
    return EmptyUploadProgress.INSTANCE;
  }

  enum EmptyUploadProgress implements UploadProgress {
    INSTANCE;

    @Override
    public Optional<UploadedPosition> current() {
      return Optional.empty();
    }

    @Override
    public Optional<UploadedPosition> verified() {
      return Optional.empty();
    }

    @Override
    public void beginTerm(final BooleanSupplier stillCurrent) {}

    @Override
    public long generation() {
      return 0L;
    }

    @Override
    public long clearedAtPosition() {
      return NO_CLEAR_POSITION;
    }

    @Override
    public boolean advance(final UploadedPosition progress) {
      return false;
    }

    @Override
    public void reset(final UploadedPosition progress) {}

    @Override
    public void clearAt(final long clearPosition) {}

    @Override
    public void applyReplicated(final UploadedPosition progress, final long clearedAtPosition) {}

    @Override
    public boolean advanceIfClearedAt(
        final UploadedPosition progress,
        final long expectedClearedAtPosition,
        final long generation) {
      return false;
    }

    @Override
    public boolean resetIfClearedAt(
        final UploadedPosition progress,
        final long expectedClearedAtPosition,
        final long generation) {
      return false;
    }

    @Override
    public boolean clearIfMismatchedHistoryAndClearedAt(
        final String activeHistoryId, final long expectedClearedAtPosition, final long generation) {
      return false;
    }
  }
}
