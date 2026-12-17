/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3.util;

import static java.util.Objects.requireNonNull;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Aggregates the results of futures published by a {@link
 * org.reactivestreams.Publisher<CompletableFuture>}.
 *
 * <p>Requests up to {@code parallelism} futures at a time, replenishing demand as each completes.
 * If a future fails, the result completes exceptionally and the subscription is cancelled.
 */
@SuppressWarnings("ReactiveStreamsSubscriberImplementation")
public class AsyncAggregatingSubscriber<T> implements Subscriber<CompletableFuture<T>> {
  private static final Logger LOG = LoggerFactory.getLogger(AsyncAggregatingSubscriber.class);

  private final ConcurrentLinkedDeque<T> results = new ConcurrentLinkedDeque<>();
  private final CompletableFuture<Collection<T>> resultsFuture = new CompletableFuture<>();
  // Count the publisher until onComplete, plus one per outstanding future.
  private final AtomicLong pending = new AtomicLong(1);
  private @Nullable Subscription subscription;
  private final long parallelism;

  public AsyncAggregatingSubscriber(final long parallelism) {
    this.parallelism = parallelism;
  }

  @Override
  public void onSubscribe(final Subscription subscription) {
    LOG.trace("Subscription started");
    this.subscription = subscription;
    subscription.request(parallelism);
  }

  @Override
  public void onNext(final CompletableFuture<T> future) {
    LOG.trace("Received next future: {}", future);
    final var upstream = requireNonNull(subscription, "Subscription not set");
    pending.incrementAndGet();
    future.whenCompleteAsync(
        (T result, @Nullable Throwable throwable) -> {
          if (throwable == null) {
            LOG.trace("Completed: {}", result);
            results.add(result);
            completeOne();
            if (!resultsFuture.isDone()) {
              upstream.request(1);
            }
          } else if (resultsFuture.completeExceptionally(throwable)) {
            LOG.trace("Future failed.", throwable);
            upstream.cancel();
          }
        });
  }

  @Override
  public void onError(final Throwable t) {
    LOG.trace("Subscription failed.", t);
    resultsFuture.completeExceptionally(t);
  }

  @Override
  public void onComplete() {
    LOG.trace("Completed subscription");
    completeOne();
  }

  private void completeOne() {
    if (pending.decrementAndGet() == 0) {
      resultsFuture.complete(results);
    }
  }

  /**
   * @return A future that is completed with the results once all of them have been collected.
   */
  public CompletableFuture<Collection<T>> result() {
    return resultsFuture;
  }
}
