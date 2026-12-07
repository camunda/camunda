/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.util.Optional;

/**
 * Tracks the last uploaded Raft log position for a single partition outside RocksDB so replicas cap
 * log compaction by uploaded entries without embedding store-relative operational state inside
 * RocksDB snapshots.
 */
public interface UploadProgress {

  /** Returns the latest known uploaded position, or empty if none has been recorded yet. */
  Optional<UploadedPosition> current();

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
   * forked backup history).
   */
  void reset(UploadedPosition progress);

  /** Clears both in-memory and persisted progress. */
  void clear();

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
    public boolean advance(final UploadedPosition progress) {
      return false;
    }

    @Override
    public void reset(final UploadedPosition progress) {}

    @Override
    public void clear() {}
  }
}
