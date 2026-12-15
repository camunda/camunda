/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftApplicationEntryCommittedPositionListener;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.CommitAwaiter;
import io.camunda.zeebe.journal.CorruptedJournalException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Waits until Raft commits at least a target application record position before returning a
 * committed Raft log index covering that position.
 *
 * <p>Because {@code StreamProcessor} processes uncommitted entries on the leader, {@code
 * CheckpointCreateProcessor} can invoke {@code takeBackup} before Raft has committed the checkpoint
 * record. Awaiting commit via {@link RaftApplicationEntryCommittedPositionListener} (with a
 * committed-log fallback for already-committed positions) prevents normal replication lag from
 * failing streaming backups. The fallback reads the log on a caller-supplied executor, so the
 * blocking read never runs on the actor that asks for the commit index. Waiters are completed on
 * the same executor, never on the Raft thread that notifies the commit, because completing a waiter
 * runs the backup's continuation, such as requesting a log upload.
 */
final class RaftCommitAwaiter implements CommitAwaiter {

  static final int MAX_PROBE_ATTEMPTS = 3;

  private static final Logger LOG = LoggerFactory.getLogger(RaftCommitAwaiter.class);

  private final LongSupplier commitIndexSupplier;
  private final Supplier<RaftLogReader> committedReaderSupplier;
  private final Executor executor;
  private final Consumer<RaftApplicationEntryCommittedPositionListener> unregisterListener;
  private final RaftApplicationEntryCommittedPositionListener listener = this::onCommittedPosition;

  private final Object lock = new Object();
  private final Set<Waiter> waiters = new HashSet<>();
  private final CompletableFuture<Void> tasksExited = new CompletableFuture<>();
  private long latestCommittedPosition = -1L;
  private int runningTasks;
  private boolean closed;

  RaftCommitAwaiter(final RaftPartitionServer server, final Executor executor) {
    this(
        server::getCommitIndex,
        server::openReader,
        executor,
        server::addCommittedEntryListener,
        server::removeCommittedEntryListener);
  }

  RaftCommitAwaiter(
      final LongSupplier commitIndexSupplier,
      final Supplier<RaftLogReader> committedReaderSupplier,
      final Executor executor,
      final Consumer<RaftApplicationEntryCommittedPositionListener> registerListener,
      final Consumer<RaftApplicationEntryCommittedPositionListener> unregisterListener) {
    this.commitIndexSupplier = Objects.requireNonNull(commitIndexSupplier, "commitIndexSupplier");
    this.committedReaderSupplier =
        Objects.requireNonNull(committedReaderSupplier, "committedReaderSupplier");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.unregisterListener = Objects.requireNonNull(unregisterListener, "unregisterListener");
    Objects.requireNonNull(registerListener, "registerListener").accept(listener);
  }

  @Override
  public CompletableFuture<Long> awaitCommitIndexForPosition(final long checkpointPosition) {
    if (checkpointPosition <= 0L) {
      return CompletableFuture.completedFuture(Math.max(0L, commitIndexSupplier.getAsLong()));
    }

    final Waiter waiter;
    synchronized (lock) {
      if (closed) {
        return CompletableFuture.failedFuture(
            new CancellationException("RaftCommitAwaiter is closed"));
      }
      if (latestCommittedPosition >= checkpointPosition) {
        return CompletableFuture.completedFuture(Math.max(0L, commitIndexSupplier.getAsLong()));
      }
      waiter = new Waiter(checkpointPosition, new CompletableFuture<>());
      waiters.add(waiter);
      runningTasks++;
    }

    waiter.future().whenComplete((ignored, err) -> claim(waiter));

    // Re-check committed log entries in case checkpointPosition was already committed before this
    // listener observed any commit callbacks (e.g. immediately after leader transition/replay).
    runTask(() -> probeCommittedLog(waiter), error -> failIfClaimed(waiter, error));

    return waiter.future();
  }

  /**
   * Reads the committed log once more after a failed read, because compaction can remove entries
   * while a reader iterates over them, or leave a reader behind that then ends early without an
   * error. A read that keeps failing fails the waiter instead of leaving it to a commit
   * notification, which never arrives on an idle partition.
   */
  private void probeCommittedLog(final Waiter waiter) {
    final long checkpointPosition = waiter.checkpointPosition();
    for (int attempt = 1; !waiter.future().isDone(); attempt++) {
      final long alreadyCommittedIndex;
      try {
        alreadyCommittedIndex = findCommittedIndexCovering(waiter);
      } catch (final CorruptedJournalException e) {
        // A corrupted log cannot prove the commit; waiting for the listener would hang the backup.
        failIfClaimed(waiter, e);
        return;
      } catch (final RuntimeException e) {
        if (attempt >= MAX_PROBE_ATTEMPTS) {
          failIfClaimed(waiter, e);
          return;
        }
        LOG.debug(
            "Failed to probe committed Raft log for position {}, retrying", checkpointPosition, e);
        continue;
      }
      if (alreadyCommittedIndex >= 0L) {
        final long resolvedIndex = Math.max(alreadyCommittedIndex, commitIndexSupplier.getAsLong());
        final boolean claimed;
        synchronized (lock) {
          if (checkpointPosition > latestCommittedPosition) {
            latestCommittedPosition = checkpointPosition;
          }
          claimed = waiters.remove(waiter);
        }
        if (claimed) {
          waiter.future().complete(resolvedIndex);
        }
      }
      return;
    }
  }

  /**
   * Cancels all waiters and stops listening for commits. The returned future completes once every
   * probe and waiter completion that runs on the executor has exited, so none of them reads the log
   * or runs a backup's continuation afterwards.
   */
  CompletableFuture<Void> closeAsync() {
    final List<Waiter> toCancel;
    final boolean noRunningTasks;
    synchronized (lock) {
      if (closed) {
        return tasksExited;
      }
      closed = true;
      toCancel = new ArrayList<>(waiters);
      waiters.clear();
      noRunningTasks = runningTasks == 0;
    }
    try {
      unregisterListener.accept(listener);
    } catch (final RuntimeException e) {
      LOG.debug("Failed to unregister Raft commit listener", e);
    }
    final var cancelled = new CancellationException("RaftCommitAwaiter is closed");
    for (final Waiter waiter : toCancel) {
      waiter.future().completeExceptionally(cancelled);
    }
    if (noRunningTasks) {
      tasksExited.complete(null);
    }
    return tasksExited;
  }

  private void onCommittedPosition(final long committedPosition) {
    final long commitIndex = Math.max(0L, commitIndexSupplier.getAsLong());
    final List<Waiter> ready = new ArrayList<>();
    synchronized (lock) {
      if (committedPosition > latestCommittedPosition) {
        latestCommittedPosition = committedPosition;
      }
      if (closed || waiters.isEmpty()) {
        return;
      }
      final var it = waiters.iterator();
      while (it.hasNext()) {
        final Waiter waiter = it.next();
        if (latestCommittedPosition >= waiter.checkpointPosition()) {
          ready.add(waiter);
          it.remove();
        }
      }
      if (ready.isEmpty()) {
        return;
      }
      runningTasks++;
    }
    runTask(
        () -> ready.forEach(waiter -> waiter.future().complete(commitIndex)),
        error -> ready.forEach(waiter -> waiter.future().completeExceptionally(error)));
  }

  /**
   * Runs a task that the caller counted in {@link #runningTasks} while holding the lock and while
   * not closed, so that {@link #closeAsync()} waits for it. Each task completes its waiters, so a
   * rejected task fails them instead.
   */
  private void runTask(final Runnable task, final Consumer<RejectedExecutionException> onRejected) {
    try {
      executor.execute(
          () -> {
            try {
              task.run();
            } finally {
              taskExited();
            }
          });
    } catch (final RejectedExecutionException e) {
      taskExited();
      onRejected.accept(e);
    }
  }

  private void taskExited() {
    final boolean lastTaskAfterClose;
    synchronized (lock) {
      runningTasks--;
      lastTaskAfterClose = closed && runningTasks == 0;
    }
    if (lastTaskAfterClose) {
      tasksExited.complete(null);
    }
  }

  /**
   * Claims the right to complete {@code waiter} by removing it from {@link #waiters}. Commit
   * notifications and {@link #closeAsync()} claim the waiters they remove there as well, so once
   * one of them claimed a waiter, for example a commit notification that completes it on the
   * executor later, no failing probe can complete it differently first.
   */
  private boolean claim(final Waiter waiter) {
    synchronized (lock) {
      return waiters.remove(waiter);
    }
  }

  private void failIfClaimed(final Waiter waiter, final Throwable error) {
    if (claim(waiter)) {
      waiter.future().completeExceptionally(error);
    }
  }

  /**
   * Reads the committed log for an entry holding {@code waiter}'s checkpoint position, stopping
   * once the waiter is done, for example because it was cancelled on close.
   *
   * @return the entry's index, or {@code -1} if the log does not hold it yet
   * @throws IllegalStateException if the reader was left behind, for example by compaction, and
   *     ended before the commit index without an error
   */
  private long findCommittedIndexCovering(final Waiter waiter) {
    final long checkpointPosition = waiter.checkpointPosition();
    // a reader that is not left behind reads at least through the commit index read before it
    final long commitIndex = commitIndexSupplier.getAsLong();
    try (final RaftLogReader reader = committedReaderSupplier.get()) {
      long nextIndex = reader.seekToAsqn(checkpointPosition);
      while (!waiter.future().isDone() && reader.hasNext()) {
        final IndexedRaftLogEntry entry = reader.next();
        if (entry.isApplicationEntry()
            && entry.getApplicationEntry().highestPosition() >= checkpointPosition) {
          return entry.index();
        }
        nextIndex = entry.index() + 1;
      }
      if (!waiter.future().isDone() && nextIndex <= commitIndex) {
        throw new IllegalStateException(
            "Committed Raft log reader ended at index %d before commit index %d"
                .formatted(nextIndex, commitIndex));
      }
      return -1L;
    }
  }

  private record Waiter(long checkpointPosition, CompletableFuture<Long> future) {}
}
