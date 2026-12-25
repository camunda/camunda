/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Subscription;

final class AsyncAggregatingSubscriberTest {

  @Test
  void shouldCompleteImmediatelyForAnEmptyPublisher() {
    // given
    final var aggregator = new AsyncAggregatingSubscriber<Integer>(2, Runnable::run);
    aggregator.onSubscribe(mock(Subscription.class));

    // when
    aggregator.onComplete();

    // then
    assertThat(aggregator.result()).isCompletedWithValueMatching(Collection::isEmpty);
  }

  @Test
  void shouldOnlyRequestAnotherFutureWhenOneCompletes() {
    // given
    final var aggregator = new AsyncAggregatingSubscriber<Integer>(2, Runnable::run);
    final var subscription = mock(Subscription.class);
    final var first = new CompletableFuture<Integer>();
    final var second = new CompletableFuture<Integer>();
    aggregator.onSubscribe(subscription);
    aggregator.onNext(first);
    aggregator.onNext(second);
    verify(subscription).request(2);
    verifyNoMoreInteractions(subscription);

    // when
    first.complete(1);

    // then
    verify(subscription).request(1);
    second.complete(2);
    verify(subscription, times(2)).request(1);
    assertThat(aggregator.result()).isNotDone();
    aggregator.onComplete();
    assertThat(aggregator.result()).isDone();
  }

  @Test
  void shouldCompleteOnlyAfterAllFuturesComplete() {
    // given
    final var aggregator = new AsyncAggregatingSubscriber<Integer>(16, Runnable::run);
    final var completed = CompletableFuture.completedFuture(1);
    final var delayed = new CompletableFuture<Integer>();

    aggregator.onSubscribe(mock(Subscription.class));
    final var result = aggregator.result();

    // when
    aggregator.onNext(completed);
    aggregator.onNext(delayed);
    aggregator.onComplete();

    // then
    assertThat(result).isNotDone();

    delayed.complete(2);
    assertThat(result).succeedsWithin(Duration.ofSeconds(5));
    assertThat(result.join()).containsExactlyInAnyOrder(1, 2);
  }

  @Test
  void shouldCancelSubscriptionIfOneFutureFails() {
    // given
    final var aggregator = new AsyncAggregatingSubscriber<Integer>(16, Runnable::run);
    final var subscription = mock(Subscription.class);
    aggregator.onSubscribe(subscription);
    aggregator.onNext(new CompletableFuture<>());
    final var failure = new RuntimeException("Failed");

    // when
    aggregator.onNext(CompletableFuture.failedFuture(failure));

    // then
    assertThat(aggregator.result())
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .withCause(failure);
    verify(subscription).cancel();
  }

  @ParameterizedTest
  @ValueSource(longs = {2, 1})
  void shouldFailIfRequestThrows(final long failingDemand) {
    // given
    final var aggregator = new AsyncAggregatingSubscriber<Integer>(2, Runnable::run);
    final var subscription = mock(Subscription.class);
    final var failure = new IllegalStateException("Request failed");
    doThrow(failure).when(subscription).request(failingDemand);

    // when
    aggregator.onSubscribe(subscription);
    if (failingDemand == 1) {
      aggregator.onNext(CompletableFuture.completedFuture(1));
    }

    // then
    assertThat(aggregator.result())
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .withCause(failure);
    verify(subscription).cancel();
  }

  @Test
  void shouldFailIfExecutorRejectsCompletion() {
    // given
    final var failure = new RejectedExecutionException("Executor closed");
    final var aggregator =
        new AsyncAggregatingSubscriber<Integer>(
            2,
            task -> {
              throw failure;
            });
    final var subscription = mock(Subscription.class);
    final var pending = new CompletableFuture<Integer>();
    aggregator.onSubscribe(subscription);
    aggregator.onNext(pending);
    aggregator.onComplete();

    // when
    pending.complete(1);

    // then
    assertThat(aggregator.result())
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .withCause(failure);
    verify(subscription).cancel();
  }

  @Test
  void shouldFailIfSubscriptionFails() {
    // given
    final var aggregator = new AsyncAggregatingSubscriber<Integer>(16, Runnable::run);
    aggregator.onSubscribe(mock(Subscription.class));
    aggregator.onNext(new CompletableFuture<>());
    final var failure = new RuntimeException("Failed");

    // when
    aggregator.onError(failure);

    // then
    assertThat(aggregator.result())
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .withCause(failure);
  }
}
