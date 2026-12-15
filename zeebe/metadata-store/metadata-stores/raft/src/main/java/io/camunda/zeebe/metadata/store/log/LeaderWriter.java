/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import io.atomix.raft.zeebe.ZeebeLogAppender;
import io.atomix.raft.zeebe.ZeebeLogAppender.AppendListener;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteFailedException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.impl.entry.EntryCodec;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.EntryApplier;
import io.camunda.zeebe.metadata.store.impl.state.StoreState;
import io.camunda.zeebe.metadata.store.impl.write.WriteEvaluator;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestReceiver.WriteHandler;
import io.camunda.zeebe.scheduler.Actor;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Handles the writes that reach the leader of the system partition: each is evaluated against the
 * applied state, appended as at most one entry, and answered once that entry is committed. A write
 * that changes nothing is answered from the state, without an entry.
 *
 * <p>One write is in flight at a time: the next is evaluated only after the entry of the previous
 * one has been applied by this broker, so that it sees what the previous wrote. A leader evaluates
 * nothing before it has applied the initial entry of its term, and with it the log of the terms
 * before, because until then the state may lack entries that are committed.
 *
 * <p>When the broker stops being the leader, the writes that are waiting fail with a {@link
 * WriteFailedException}. So does a write whose entry did not commit; that entry may still be
 * committed by a later leader.
 */
public final class LeaderWriter extends Actor implements WriteHandler {

  private static final Duration READY_CHECK_INTERVAL = Duration.ofMillis(10);
  private static final Duration IN_FLIGHT_CHECK_INTERVAL = Duration.ofMillis(100);

  private final MetaStoreStateMachine machine;
  private final Supplier<Optional<ZeebeLogAppender>> appender;
  private final LongSupplier currentTerm;
  private final String producerVersion;
  private final LongSupplier clock;
  private final Duration readyTimeout;

  // the writes that have not been answered, so that closing finds them even if the actor discards
  // the job that would have queued them
  private final Set<Request> pending = ConcurrentHashMap.newKeySet();
  private volatile boolean closed;

  // only touched on the actor
  private final ArrayDeque<Request> queue = new ArrayDeque<>();
  private boolean busy;
  // the write whose entry is appended but not committed, and the term it was appended in
  private @Nullable Request inFlight;
  private long inFlightTerm;

  /**
   * @param machine the state that writes are evaluated against; it must run on this broker
   * @param appender the log appender of the system partition, which is empty unless this broker is
   *     the leader
   * @param currentTerm the Raft term of this broker
   * @param producerVersion the Camunda version that is stored with the namespaces an entry changes
   * @param clock the clock whose time an entry records, in milliseconds since the epoch
   * @param readyTimeout how long a write waits for the leader to have applied the initial entry of
   *     its term
   */
  public LeaderWriter(
      final MetaStoreStateMachine machine,
      final Supplier<Optional<ZeebeLogAppender>> appender,
      final LongSupplier currentTerm,
      final String producerVersion,
      final LongSupplier clock,
      final Duration readyTimeout) {
    super("MetaStoreLeaderWriter");
    this.machine = machine;
    this.appender = appender;
    this.currentTerm = currentTerm;
    this.producerVersion = producerVersion;
    this.clock = clock;
    this.readyTimeout = readyTimeout;
  }

  @Override
  public CompletableFuture<Void> write(final Batch batch) {
    return submit(state -> WriteEvaluator.evaluate(state, batch));
  }

  @Override
  public CompletableFuture<Void> deleteNamespace(final Namespace namespace) {
    return submit(state -> List.of(WriteEvaluator.evaluateDeleteNamespace(state, namespace)));
  }

  private CompletableFuture<Void> submit(
      final Function<StoreState, List<NamespaceEntry>> evaluation) {
    final var request = new Request(evaluation, currentTerm.getAsLong());
    pending.add(request);
    // on the completing thread, not the actor: a closed actor discards the job, which would keep a
    // write that was rejected at or after the close in here for good
    request.result.whenCompleteAsync((ok, error) -> pending.remove(request), Runnable::run);
    if (closed) {
      failClosed(request);
      return request.result;
    }
    actor.run(
        () -> {
          queue.add(request);
          next();
        });
    return request.result;
  }

  @Override
  protected void onActorClosing() {
    // the flag first: a write that adds itself to the pending ones after this sees it
    closed = true;
    pending.forEach(this::failClosed);
  }

  /** The number of writes that have not been answered. */
  int pendingWrites() {
    return pending.size();
  }

  private void failClosed(final Request request) {
    request.result.completeExceptionally(
        new StoreClosedException("Expected the store to be open, but it is closed"));
  }

  private void next() {
    if (busy || queue.isEmpty()) {
      return;
    }
    busy = true;
    process(queue.peek());
  }

  private void process(final Request request) {
    final var leaderAppender = appender.get();
    if (leaderAppender.isEmpty()) {
      failAll(notLeader());
      return;
    }
    if (request.term != currentTerm.getAsLong()) {
      finish(
          request,
          new WriteFailedException(
              "Expected the leadership that the write was made to, but a new term has started"));
      return;
    }
    if (machine.appliedTerm() != currentTerm.getAsLong()) {
      // the initial entry of this term is not applied yet; the time to wait starts with the turn of
      // the write, not when it was queued behind others
      if (request.deadline == 0) {
        request.deadline = clock.getAsLong() + readyTimeout.toMillis();
      }
      if (clock.getAsLong() >= request.deadline) {
        failAll(
            new WriteFailedException(
                "Expected the leader to have applied the initial entry of its term, but it did not within %s"
                    .formatted(readyTimeout)));
      } else {
        actor.schedule(READY_CHECK_INTERVAL, () -> process(request));
      }
      return;
    }

    final List<NamespaceEntry> changes;
    try {
      changes = request.evaluation.apply(machine.state());
    } catch (final RuntimeException e) {
      finish(request, e);
      return;
    }
    if (changes.isEmpty()) {
      finish(request, null);
      return;
    }
    append(leaderAppender.get(), request, changes);
  }

  private void append(
      final ZeebeLogAppender leaderAppender,
      final Request request,
      final List<NamespaceEntry> changes) {
    final var data = EntryCodec.encode(new Entry(producerVersion, clock.getAsLong(), changes));
    final var rejection = dryRun(data);
    if (rejection != null) {
      finish(request, rejection);
      return;
    }
    final long sequence = machine.lastSequence() + 1;
    inFlight = request;
    inFlightTerm = currentTerm.getAsLong();
    watchInFlight(request);
    leaderAppender.appendEntry(
        sequence, sequence, ByteBuffer.wrap(data), new InFlightListener(request));
  }

  /**
   * An entry that no replica can apply, the leader's own included, would stop every replica for
   * good, so the leader applies the bytes it is about to append, as a follower reads them, to its
   * state first. The result is discarded: the state changes only once the entry is committed.
   *
   * @return why the entry must not be appended, or null if every replica can apply it
   */
  private @Nullable WriteFailedException dryRun(final byte[] data) {
    try {
      EntryApplier.apply(
          machine.state(), machine.appliedIndex() + 1, EntryCodec.decode(new UnsafeBuffer(data)));
      return null;
    } catch (final RuntimeException e) {
      return new WriteFailedException(
          "Expected an entry that every replica can apply, so it was not appended: "
              + e.getMessage(),
          e);
    }
  }

  /**
   * Raft does not call the listener of an entry that commits after its role stopped, so a write
   * could wait for ever, and with it every write behind it. The write ends when this broker is not
   * the leader of the term that appended it any more, as it cannot tell whether the entry commits.
   */
  private void watchInFlight(final Request request) {
    actor.schedule(
        IN_FLIGHT_CHECK_INTERVAL,
        () -> {
          if (inFlight != request) {
            return;
          }
          if (appender.get().isEmpty() || currentTerm.getAsLong() != inFlightTerm) {
            finish(
                request,
                new WriteFailedException(
                    "Expected to learn whether the entry was committed, but this broker stopped being the leader first; a later leader may still commit it"));
          } else {
            watchInFlight(request);
          }
        });
  }

  /** Answers the write, and goes on once this broker has applied the entry. */
  private void committed(final Request request, final long index) {
    inFlight = null;
    request.result.complete(null);
    actor.runOnCompletion(
        machine.awaitApplied(index),
        (ok, error) -> {
          if (error != null) {
            failAll(
                error instanceof final ClusterMetadataStoreException e
                    ? e
                    : new WriteFailedException("Expected the entry to be applied", error));
          } else {
            queue.poll();
            busy = false;
            next();
          }
        });
  }

  /** Ends the write at the head of the queue and goes on with the next one. */
  private void finish(final Request request, final @Nullable RuntimeException error) {
    inFlight = null;
    if (error == null) {
      request.result.complete(null);
    } else {
      request.result.completeExceptionally(error);
    }
    queue.poll();
    busy = false;
    // scheduled, not called: a queue of writes that finish at once would otherwise recurse once
    // for each of them
    actor.submit(this::next);
  }

  private void failAll(final ClusterMetadataStoreException error) {
    inFlight = null;
    queue.forEach(request -> request.result.completeExceptionally(error));
    queue.clear();
    busy = false;
  }

  private static WriteFailedException notLeader() {
    return new WriteFailedException(
        "Expected to be the leader of the system partition, but this broker is not any more");
  }

  private static WriteFailedException unwritten(final Throwable error) {
    return new WriteFailedException(
        "Expected the entry to be written to the log, but it was not: " + error.getMessage(),
        error);
  }

  private static WriteFailedException uncommitted(final Throwable error) {
    return new WriteFailedException(
        "Expected the entry to be committed, but it was not; a later leader may still commit it: "
            + error.getMessage(),
        error);
  }

  /**
   * Hands the outcome of an appended entry to the actor. An outcome that arrives after its write
   * has ended, for example because the leader stopped watching it, is ignored.
   */
  private final class InFlightListener implements AppendListener {
    private final Request request;

    private InFlightListener(final Request request) {
      this.request = request;
    }

    @Override
    public void onWriteError(final Throwable error) {
      whileInFlight(() -> finish(request, unwritten(error)));
    }

    @Override
    public void onCommit(final long index, final long highestPosition) {
      whileInFlight(() -> committed(request, index));
    }

    @Override
    public void onCommitError(final long index, final Throwable error) {
      whileInFlight(() -> finish(request, uncommitted(error)));
    }

    private void whileInFlight(final Runnable outcome) {
      actor.run(
          () -> {
            if (inFlight == request) {
              outcome.run();
            }
          });
    }
  }

  private static final class Request {
    private final Function<StoreState, List<NamespaceEntry>> evaluation;
    private final CompletableFuture<Void> result = new CompletableFuture<>();
    // the term of the leadership that the request was made to: it fails if that term has ended
    private final long term;
    private long deadline;

    private Request(final Function<StoreState, List<NamespaceEntry>> evaluation, final long term) {
      this.evaluation = evaluation;
      this.term = term;
    }
  }
}
