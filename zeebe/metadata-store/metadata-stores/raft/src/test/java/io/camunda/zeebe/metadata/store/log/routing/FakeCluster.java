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
import java.net.ConnectException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Brokers that reach each other by member id, as the cluster communication does: a request is
 * encoded, handed to the handler that the member registered for the subject and answered with
 * encoded bytes. A member that is down, or has no handler, fails the request.
 */
public final class FakeCluster {

  private final Map<MemberId, Node> nodes = new ConcurrentHashMap<>();
  private final Map<MemberId, Throwable> lostAnswers = new ConcurrentHashMap<>();

  public ClusterCommunicationService communicationOf(final MemberId member) {
    return nodes.computeIfAbsent(member, ignored -> new Node());
  }

  /** The member handles the requests, but the answer is lost, as when a connection closes. */
  void loseAnswersOf(final MemberId member, final Throwable error) {
    lostAnswers.put(member, error);
  }

  void stop(final MemberId member) {
    nodes.remove(member);
  }

  private final class Node implements ClusterCommunicationService {

    private final Map<String, Function<byte[], CompletableFuture<byte[]>>> handlers =
        new ConcurrentHashMap<>();

    @Override
    public <M, R> CompletableFuture<R> send(
        final String subject,
        final M message,
        final Function<M, byte[]> encoder,
        final Function<byte[], R> decoder,
        final MemberId toMemberId,
        final Duration timeout) {
      final var target = nodes.get(toMemberId);
      final var handler = target == null ? null : target.handlers.get(subject);
      if (handler == null) {
        return CompletableFuture.failedFuture(new ConnectException("no handler on " + toMemberId));
      }
      final var answered = handler.apply(encoder.apply(message));
      final var lost = lostAnswers.get(toMemberId);
      if (lost != null) {
        return answered.thenCompose(ignored -> CompletableFuture.<R>failedFuture(lost));
      }
      return answered.thenApply(decoder);
    }

    @Override
    public <M, R> void replyTo(
        final String subject,
        final Function<byte[], M> decoder,
        final Function<M, CompletableFuture<R>> handler,
        final Function<R, byte[]> encoder) {
      handlers.put(subject, bytes -> handler.apply(decoder.apply(bytes)).thenApply(encoder));
    }

    @Override
    public void unsubscribe(final String subject) {
      handlers.remove(subject);
    }

    @Override
    public <M> void broadcast(
        final String subject,
        final M message,
        final Function<M, byte[]> encoder,
        final boolean reliable) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <M> void multicast(
        final String subject,
        final M message,
        final Function<M, byte[]> encoder,
        final Set<MemberId> memberIds,
        final boolean reliable) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <M> void unicast(
        final String subject,
        final M message,
        final Function<M, byte[]> encoder,
        final MemberId memberId,
        final boolean reliable) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <M> void consume(
        final String subject,
        final Function<byte[], M> decoder,
        final Consumer<M> handler,
        final Executor executor) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <M> void consume(
        final String subject,
        final Function<byte[], M> decoder,
        final BiConsumer<MemberId, M> handler,
        final Executor executor) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <M, R> void replyTo(
        final String subject,
        final Function<byte[], M> decoder,
        final BiFunction<MemberId, M, R> handler,
        final Function<R, byte[]> encoder,
        final Executor executor) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <M, R> void replyToAsync(
        final String subject,
        final Function<byte[], M> decoder,
        final Function<M, CompletableFuture<R>> handler,
        final Function<R, byte[]> encoder,
        final Executor executor) {
      throw new UnsupportedOperationException();
    }
  }
}
