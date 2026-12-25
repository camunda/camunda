/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import static io.camunda.zeebe.util.Unit.unit;

import io.atomix.raft.RaftCommitListener;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ViewStalledException;
import io.camunda.zeebe.metadata.store.api.Subscription.CloseReason;
import io.camunda.zeebe.metadata.store.impl.entry.EntryCodec;
import io.camunda.zeebe.metadata.store.impl.state.EntryApplier;
import io.camunda.zeebe.metadata.store.impl.state.StoreState;
import io.camunda.zeebe.metadata.store.impl.watch.WatchRegistry;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Applies the committed entries of the system partition's log to the {@link StoreState}, in log
 * order, on one actor. Every broker that has the partition runs one, voter or passive member, so
 * every replica ends with the same state; it does not matter which role the broker has or whether
 * it is the leader.
 *
 * <p>The log is the only record of the store: when the machine starts it applies it from the first
 * entry. It never skips an entry. An entry that it cannot read or apply stalls it for good: the
 * state stops at the last entry that it applied, the waiters fail and the watches end, because a
 * state that went on past the entry would differ from the other replicas.
 *
 * <p>The entries of the Raft protocol itself are not applied, but they count as applied, so that a
 * waiter for the index of any entry is completed.
 */
public final class MetaStoreStateMachine extends Actor {

  private static final Logger LOG = LoggerFactory.getLogger(MetaStoreStateMachine.class);

  private final CommittedLog log;
  private final RaftCommitListener commitListener = index -> actor.run(this::applyCommitted);
  private final WatchRegistry watches;
  private final TreeMap<Long, List<CompletableActorFuture<Void>>> waiters = new TreeMap<>();

  private final Set<CompletableActorFuture<?>> pending = ConcurrentHashMap.newKeySet();
  private volatile boolean started;
  private volatile boolean closed;
  private volatile StoreState state = StoreState.empty();
  private volatile long appliedIndex;
  private volatile long lastSequence;
  private volatile long appliedTerm;
  private @Nullable RaftLogReader reader;
  private volatile @Nullable ViewStalledException stalled;

  public MetaStoreStateMachine(final CommittedLog log) {
    this.log = log;
    // until the replay ended, the namespace of a new watch is checked by its registration, which
    // runs on the actor after the replay
    watches = new WatchRegistry(actor::run, () -> state, () -> started);
  }

  /** The state after the last applied entry; safe to read from any thread. */
  public StoreState state() {
    return state;
  }

  /** The reason the machine stopped applying the log, or null while it applies it. */
  public @Nullable ViewStalledException stalled() {
    return stalled;
  }

  /** Whether the machine closed, after which every call to it fails. */
  public boolean isClosed() {
    return closed;
  }

  /**
   * Whether the view is ready: the machine applied the log that the replica had when it started,
   * and it still applies the log. Until then a read can miss entries of that log. A replica that
   * leads is ready once it applied the initial entry of its term, so that it does not answer from
   * the state of an earlier leader.
   *
   * <p>Ready does not mean caught up: a follower serves the log it had and applies the rest as it
   * is committed, and a consumer gets the difference as events on its watches.
   *
   * @param leaderTerm the term in which this replica leads, or 0 if it does not lead
   */
  public boolean isReady(final long leaderTerm) {
    return started && !closed && stalled == null && appliedTerm >= leaderTerm;
  }

  /**
   * The Raft index of the last entry that was applied. Raft indexes start at 1, so 0 means that no
   * entry has been applied yet.
   */
  public long appliedIndex() {
    return appliedIndex;
  }

  /**
   * The private sequence number of the last application entry that was applied: the lowest and
   * highest positions that Raft requires of application entries, without gaps. A leader that writes
   * the next entry continues from it, also after a restart, because it is read from the log.
   */
  public long lastSequence() {
    return lastSequence;
  }

  /**
   * The term of the last entry that was applied, 0 before the first. A leader has applied the
   * initial entry of its term, and so the whole log before it, when this is its term.
   */
  public long appliedTerm() {
    return appliedTerm;
  }

  public WatchRegistry watches() {
    return watches;
  }

  /**
   * Reads the state on the actor: after the replay of the log, after every entry applied before the
   * read runs, and after every watch registered before the call. A read on a view that stalled
   * fails with the reason, as its state no longer follows the log.
   */
  public <T> ActorFuture<T> read(final Function<StoreState, T> reader) {
    if (closed) {
      return CompletableActorFuture.completedExceptionally(closedException());
    }
    final var future = new CompletableActorFuture<T>();
    // tracked like a waiter, so that the closing fails a read whose job the actor discards
    pending.add(future);
    future.onComplete((ignored, error) -> pending.remove(future), Runnable::run);
    if (closed) {
      failClosed(future);
      return future;
    }
    // not run: called from the actor, run puts the read in front of a watch registered just before
    actor.submit(
        () -> {
          final var reason = stalled;
          if (reason != null) {
            future.completeExceptionally(reason);
            return;
          }
          try {
            future.complete(reader.apply(state));
          } catch (final RuntimeException e) {
            future.completeExceptionally(e);
          }
        });
    return future;
  }

  /**
   * Completes when the entry at the Raft index, or a later one, has been applied. Fails with a
   * {@link ViewStalledException} if the machine cannot apply the log, and with a {@link
   * StoreClosedException} if it closes first.
   */
  public ActorFuture<Void> awaitApplied(final long index) {
    if (closed) {
      return CompletableActorFuture.completedExceptionally(closedException());
    }
    final var future = new CompletableActorFuture<Void>();
    // Tracked before it is scheduled: a job that the actor discards because it closes or is closed
    // never runs, so the closing has to find the future in here to fail it.
    pending.add(future);
    future.onComplete((ignored, error) -> pending.remove(future), Runnable::run);
    if (closed) {
      // the machine closed after the check above, and its closing may have missed the future
      failClosed(future);
      return future;
    }
    actor.run(
        () -> {
          if (appliedIndex >= index) {
            // an entry that was applied before a stall stays answered, as the state still holds it
            future.complete(unit());
          } else if (stalled != null) {
            future.completeExceptionally(stalled);
          } else {
            waiters.computeIfAbsent(index, ignored -> new ArrayList<>()).add(future);
          }
        });
    return future;
  }

  @Override
  protected void onActorStarting() {
    reader = log.openReader();
    log.addCommitListener(commitListener);
  }

  @Override
  protected void onActorStarted() {
    // replayed after the start completed, so that a long log does not hold up the broker; this
    // still runs before any job submitted from outside, so reads and watches come after it. An
    // entry that cannot be applied stalls the view like any later one.
    applyCommitted();
    started = true;
  }

  @Override
  protected void onActorClosing() {
    log.removeCommitListener(commitListener);
    if (reader != null) {
      reader.close();
    }
    // the flag first: a call that adds itself to the pending requests after this sees it
    closed = true;
    waiters.clear();
    pending.forEach(this::failClosed);
    watches.closeAll(CloseReason.STORE_CLOSED);
  }

  /**
   * Fails the request, if no one else has: the closing and a caller that sees the flag compete for
   * it, and a future must not be completed twice.
   */
  private void failClosed(final CompletableActorFuture<?> future) {
    if (pending.remove(future)) {
      future.completeExceptionally(closedException());
    }
  }

  private static StoreClosedException closedException() {
    return new StoreClosedException("Expected the store to be open, but it is closed");
  }

  private void applyCommitted() {
    final var current = reader;
    if (stalled != null || current == null) {
      return;
    }
    long entryIndex = appliedIndex + 1;
    try {
      while (current.hasNext()) {
        final var entry = current.next();
        entryIndex = entry.index();
        apply(entry);
      }
    } catch (final RuntimeException e) {
      stall(entryIndex, e);
      return;
    }
    completeWaiters();
  }

  private void apply(final IndexedRaftLogEntry indexed) {
    if (indexed.index() != appliedIndex + 1) {
      // the log is the only record of the store, so an entry that is missing, as after a compaction
      // that this design does not handle, must not be passed over
      throw new IllegalStateException(
          "Expected the entry at index %d, but the log has index %d"
              .formatted(appliedIndex + 1, indexed.index()));
    }
    if (indexed.isApplicationEntry()) {
      final var application = indexed.getApplicationEntry();
      final var writer = application.dataWriter();
      final var data = new UnsafeBuffer(new byte[writer.getLength()]);
      writer.write(data, 0);

      final var applied = EntryApplier.apply(state, indexed.index(), EntryCodec.decode(data));
      state = applied.state();
      lastSequence = application.highestPosition();
      appliedIndex = indexed.index();
      appliedTerm = indexed.term();
      watches.dispatch(applied.changes());
    } else {
      // Raft's own entries, such as a configuration change, are applied as well: the published view
      // accounts for every committed entry, so a reader that awaited the index sees its position
      state = new StoreState(indexed.index(), state.namespaces());
      appliedIndex = indexed.index();
      appliedTerm = indexed.term();
    }
  }

  private void completeWaiters() {
    final var done = waiters.headMap(appliedIndex, true);
    done.values().forEach(futures -> futures.forEach(future -> future.complete(unit())));
    done.clear();
  }

  private void stall(final long index, final RuntimeException cause) {
    LOG.error(
        "Expected to apply the entry at index {} of the system partition, but it failed. The meta store stops at index {}, as it must not skip an entry.",
        index,
        appliedIndex,
        cause);
    final var error =
        new ViewStalledException(
            "Expected to apply the entry at index %d, but it failed: %s"
                .formatted(index, String.valueOf(cause.getMessage())));
    error.initCause(cause);
    stalled = error;
    log.removeCommitListener(commitListener);
    // what was applied before the failing entry is published, so a request for it is answered
    completeWaiters();
    waiters.values().forEach(futures -> futures.forEach(f -> f.completeExceptionally(error)));
    waiters.clear();
    watches.closeAll(CloseReason.VIEW_STALLED);
  }
}
