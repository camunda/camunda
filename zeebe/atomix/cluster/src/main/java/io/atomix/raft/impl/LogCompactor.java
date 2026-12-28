/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.impl;

import io.atomix.raft.metrics.RaftServiceMetrics;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.util.VisibleForTesting;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LogCompactor {
  private static final Logger LOGGER = LoggerFactory.getLogger(LogCompactor.class);

  private final ThreadContext threadContext;
  private final RaftLog log;
  private final BooleanSupplier isLeader;

  // Don't compact everything, leave enough entries so that slow followers are not forced into
  // snapshot replication immediately.
  private final int replicationThreshold;

  // hard coupled state
  private final RaftServiceMetrics metrics;

  // used when performing compaction; may be updated from a different thread
  private volatile long compactableIndex;
  private @Nullable CompletableFuture<Boolean> emergencyCompaction;

  public LogCompactor(
      final ThreadContext threadContext,
      final RaftLog log,
      final int replicationThreshold,
      final RaftServiceMetrics metrics) {
    this(threadContext, log, replicationThreshold, metrics, () -> false);
  }

  public LogCompactor(
      final ThreadContext threadContext,
      final RaftLog log,
      final int replicationThreshold,
      final RaftServiceMetrics metrics,
      final BooleanSupplier isLeader) {
    this.isLeader = isLeader;
    this.threadContext = threadContext;
    this.log = log;
    this.replicationThreshold = replicationThreshold;
    this.metrics = metrics;
  }

  @VisibleForTesting
  public long getCompactableIndex() {
    return compactableIndex;
  }

  /**
   * Sets the compactable index to the given index; this will cause a call to {@link #compact()} or
   * {@link #compactIgnoringReplicationThreshold()} to compact the log up to the given index here.
   *
   * <p>NOTE: this method is thread safe
   */
  @VisibleForTesting
  void setCompactableIndex(final long index) {
    LOGGER.trace("Updated compactable index to {}", index);
    compactableIndex = index;
  }

  /**
   * Assumes our snapshots are being taken asynchronously, and we regularly update the compactable
   * index. It can happen that nothing is compacted (e.g. there are no snapshots since the last
   * compaction).
   *
   * <p>The log is compacted up to the latest compactable index, minus the configured replication
   * threshold. This is done in order to avoid replicating snapshots too much, which is often times
   * more expensive than replicating some entries.
   *
   * @return true if any data was deleted, false otherwise
   */
  public boolean compact() {
    threadContext.checkThread();
    // Waiting for the force's read lock would stop the leader's heartbeat timeout. Retry before
    // its next force. Followers can have a continuous pipeline with no idle gap to retry in.
    if (isLeader.getAsBoolean()
        && log.deferCompaction(() -> threadContext.execute(this::retryCompaction))) {
      return false;
    }

    // A snapshot arriving during a disk-full retry must not downgrade it to normal compaction.
    final var emergency = emergencyCompaction;
    emergencyCompaction = null;
    final long index =
        emergency == null ? compactableIndex - replicationThreshold : compactableIndex;
    final boolean compacted;
    try (final var ignored = metrics.compactionTime()) {
      compacted = log.deleteUntil(index);
      LOGGER.debug("Compacted log up to index {}", index);
    } catch (final RuntimeException e) {
      LOGGER.error("Failed to compact up to index {}", index, e);
      if (emergency != null) {
        emergency.completeExceptionally(e);
      }
      throw e;
    }
    if (emergency != null) {
      emergency.complete(compacted);
    }
    return compacted;
  }

  /**
   * Assumes our snapshots are being taken asynchronously, and we regularly update the compactable
   * index. It can happen that nothing is compacted (e.g. there are no snapshots since the last
   * compaction).
   *
   * <p>The log is compacted up to the latest compactable index, ignoring the replication threshold.
   *
   * @return completes on Raft after compaction, with whether any data was deleted
   */
  public CompletableFuture<Boolean> compactIgnoringReplicationThreshold() {
    threadContext.checkThread();
    if (emergencyCompaction != null) {
      return emergencyCompaction;
    }
    final var result = new CompletableFuture<Boolean>();
    emergencyCompaction = result;
    compact();
    return result;
  }

  /** Compacts the log based on the snapshot store's lowest compaction bound. */
  public void compactFromSnapshots(final PersistedSnapshotStore snapshotStore) {
    snapshotStore.getCompactionBound().onComplete(this::onSnapshotCompactionBound, threadContext);
  }

  private void retryCompaction() {
    if (log.isOpen()) {
      compact(); // use the latest snapshot bound
    }
  }

  private void onSnapshotCompactionBound(final Long index, final Throwable error) {
    if (error != null) {
      LOGGER.error(
          "Expected to compact logs, but could not the compaction bound from the snapshot store",
          error);
      return;
    }

    LOGGER.debug("Scheduling log compaction up to index {}", index);
    setCompactableIndex(index);
    compact();
  }
}
