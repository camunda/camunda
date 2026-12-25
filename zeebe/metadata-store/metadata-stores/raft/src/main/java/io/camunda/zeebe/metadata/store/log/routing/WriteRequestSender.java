/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log.routing;

import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.cluster.messaging.MessagingException.NoRemoteHandler;
import io.atomix.cluster.messaging.MessagingException.NoSuchMemberException;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteTimeoutException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.log.routing.WriteMessages.WriteRequest;
import io.camunda.zeebe.metadata.store.log.routing.WriteMessages.WriteResponse;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import java.net.ConnectException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Sends a batch to the leader of the system partition, from any broker, voter or passive member.
 * The leader is looked up in the topology for each attempt, so that the next request after a change
 * of leader reaches the new one. An attempt is made again, after a short delay, when the leader is
 * not known yet, when the broker that was reached is not the leader any more, and when the request
 * is known not to have been delivered. A request that may have been delivered, such as one whose
 * connection closed before the answer, is not sent again, because the leader may have committed it
 * and a replay could be rejected by the condition that the first attempt satisfied: the call fails
 * with a {@link WriteTimeoutException}, which says that the batch may have been committed. The call
 * fails with a {@link WriteTimeoutException} when nothing has committed or rejected the batch after
 * the request timeout, the one of the data partitions.
 *
 * <p>This is only the routing: whatever the leader decides about the batch is returned as it is.
 */
public final class WriteRequestSender extends Actor {

  private final ClusterCommunicationService communication;
  private final Supplier<@Nullable MemberId> leader;
  private final Duration requestTimeout;
  private final Duration retryDelay;
  // Tracked before the request is scheduled: a job that the actor discards because it closes, or is
  // closed, never runs, so the closing has to find the call in here to fail it.
  private final Set<CompletableActorFuture<Void>> pending = ConcurrentHashMap.newKeySet();
  private volatile boolean closed;

  /**
   * @param leader the leader of the system partition in the topology, or null while it is unknown
   * @param requestTimeout how long a call waits in all, the request timeout of the data partitions
   * @param retryDelay how long to wait before another attempt
   */
  public WriteRequestSender(
      final ClusterCommunicationService communication,
      final Supplier<@Nullable MemberId> leader,
      final Duration requestTimeout,
      final Duration retryDelay) {
    super("MetaStoreWriteRequestSender");
    this.communication = communication;
    this.leader = leader;
    this.requestTimeout = requestTimeout;
    this.retryDelay = retryDelay;
  }

  /**
   * Writes the batch through the leader. Fails with the error that the leader answers, for example
   * a failed condition, or with a {@link WriteTimeoutException}.
   */
  public ActorFuture<Void> send(final Batch batch) {
    return send(new WriteRequest.Batched(batch));
  }

  /** Deletes the namespace through the leader, with the same retries and failures as a batch. */
  public ActorFuture<Void> deleteNamespace(final Namespace namespace) {
    return send(new WriteRequest.DeleteNamespace(namespace));
  }

  private ActorFuture<Void> send(final WriteRequest request) {
    final var result = new CompletableActorFuture<Void>();
    final var bytes = WriteMessages.encode(request);
    pending.add(result);
    result.onComplete((ok, error) -> pending.remove(result), Runnable::run);
    if (closed) {
      failClosed(result);
      return result;
    }
    actor.run(
        () -> {
          final var timeout =
              actor.schedule(
                  requestTimeout,
                  () -> {
                    // an answer that was queued with the deadline may have run first, before the
                    // cancellation below
                    if (!result.isDone()) {
                      result.completeExceptionally(
                          new WriteTimeoutException(
                              "Expected the write to be answered by the leader of the system partition within %s, but it was not"
                                  .formatted(requestTimeout)));
                    }
                  });
          actor.runOnCompletion(result, (ok, error) -> timeout.cancel());
          attempt(bytes, result);
        });
    return result;
  }

  @Override
  protected void onActorClosing() {
    // the flag first: a call that adds itself to the pending ones after this sees it
    closed = true;
    pending.forEach(this::failClosed);
  }

  /**
   * Fails the call, if no one else has: the closing and a caller that sees the flag compete for it,
   * and a future must not be completed twice.
   */
  private void failClosed(final CompletableActorFuture<Void> result) {
    if (pending.remove(result)) {
      result.completeExceptionally(
          new StoreClosedException("Expected the store to be open, but it is closed"));
    }
  }

  private void attempt(final byte[] request, final CompletableActorFuture<Void> result) {
    if (result.isDone()) {
      return;
    }
    final var target = leader.get();
    if (target == null) {
      retryLater(request, result);
      return;
    }

    communication
        .<byte[], byte[]>send(
            WriteMessages.SUBJECT, request, bytes -> bytes, bytes -> bytes, target, requestTimeout)
        .whenCompleteAsync((response, error) -> onAnswer(request, result, response, error), actor);
  }

  private void onAnswer(
      final byte[] request,
      final CompletableActorFuture<Void> result,
      final byte @Nullable [] response,
      final @Nullable Throwable error) {
    if (result.isDone()) {
      return;
    }
    if (error != null || response == null) {
      if (error != null && !neverDelivered(error)) {
        result.completeExceptionally(
            new WriteTimeoutException(
                "Expected an answer of the leader of the system partition, but the request failed after it may have been delivered, so the write may have been committed",
                error));
        return;
      }
      retryLater(request, result);
      return;
    }

    final WriteResponse decoded;
    try {
      decoded = WriteMessages.decodeResponse(response);
    } catch (final RuntimeException e) {
      // the leader answered, so it may have committed the batch: like a lost answer, this is not
      // input of the caller and the request is not sent again
      result.completeExceptionally(
          new WriteTimeoutException(
              "Expected a readable answer of the leader of the system partition, but it could not be read, so the write may have been committed",
              e));
      return;
    }
    switch (decoded) {
      case final WriteResponse.Written ignored -> complete(result);
      case final WriteResponse.NotLeader ignored -> retryLater(request, result);
      case final WriteResponse.Failed failed -> result.completeExceptionally(failed.error());
    }
  }

  /** Whether the failure says that the request did not reach a handler, so sending it is safe. */
  private static boolean neverDelivered(final Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConnectException
          || cause instanceof NoSuchMemberException
          || cause instanceof NoRemoteHandler) {
        return true;
      }
    }
    return false;
  }

  private void retryLater(final byte[] request, final CompletableActorFuture<Void> result) {
    actor.schedule(retryDelay, () -> attempt(request, result));
  }

  /** A {@code Void} future completes with null, which NullAway does not accept as a value. */
  @SuppressWarnings("NullAway")
  private static void complete(final CompletableActorFuture<Void> result) {
    result.complete(null);
  }
}
