/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.lang.Thread.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class CompletableActorFutureTest {

  @AutoClose private static final ExecutorService EXECUTOR = Executors.newWorkStealingPool();

  @Nested
  public class CompletionTimestamp {
    @Test
    public void shouldBeSetWhenCreatedCompleted() {
      // when
      final var future = CompletableActorFuture.completed();

      // then
      assertThat(future.getCompletedAt()).isNotZero();
    }

    @Test
    public void shouldBeSetWhenCreatedCompletedExceptionally() {
      // when
      final var future = CompletableActorFuture.completedExceptionally(new RuntimeException());

      // then
      assertThat(future.getCompletedAt()).isNotZero();
    }

    @Test
    public void shouldBeSetWhenCompletedExceptionally() {
      // given
      final var future = new CompletableActorFuture<Void>();

      // when
      future.completeExceptionally(new RuntimeException());

      // then
      assertThat(future.getCompletedAt()).isNotZero();
    }
  }

  @Nested
  public class Catching {
    @Test
    public void shouldReturnExceptionalFutureWhenSupplierThrows() {
      // given
      final Supplier<ActorFuture<Void>> supplier =
          () -> {
            throw new RuntimeException("Expected");
          };

      // when
      final var future = CompletableActorFuture.catching(supplier);

      assertThat(future.getException()).hasMessage("Expected");
    }

    @Test
    public void shouldReturnFutureWhenSupplierCompletes() {
      // given
      final Supplier<ActorFuture<String>> supplier =
          () -> CompletableActorFuture.completed("value");

      // when
      final var future = CompletableActorFuture.catching(supplier);

      // then
      assertThat(future.join()).isEqualTo("value");
    }
  }

  @Nested
  class VoidContinuations {
    @Test
    public void shouldConsumeFutureResult() {
      // given
      final var consumed = new AtomicReference<String>();

      // when
      final var future =
          CompletableActorFuture.completed("value").thenAccept(consumed::set, EXECUTOR);

      // then
      assertThat(future.join()).isNull();
      assertThat(consumed).hasValue("value");
    }

    @Test
    public void shouldRunAfterFutureCompletes() {
      // given
      final var ran = new AtomicBoolean();

      // when
      final var future =
          CompletableActorFuture.completed("value").thenRun(() -> ran.set(true), EXECUTOR);

      // then
      assertThat(future.join()).isNull();
      assertThat(ran).isTrue();
    }

    @Test
    public void shouldPropagateFailureWithoutRunningContinuation() {
      // given
      final var ran = new AtomicBoolean();
      final var exception = new RuntimeException("Expected");

      // when
      final var future =
          CompletableActorFuture.completedExceptionally(exception)
              .thenRun(() -> ran.set(true), EXECUTOR);

      // then
      assertThat(future)
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withMessageContaining("Expected");
      assertThat(ran).isFalse();
    }
  }

  @Nested
  class TraverseIgnoring {
    @Test
    public void shouldReturnCompletedFutureWhenCollectionIsEmpty() {
      assertThat(
              CompletableActorFuture.traverseIgnoring(
                  List.of(),
                  a ->
                      CompletableActorFuture.<Void>completedExceptionally(
                          new RuntimeException("Expected")),
                  EXECUTOR))
          .isDone();
    }

    @Test
    public void shouldRunAllFuturesSequentially() {
      // given
      final var count = 1000;
      final var list = new ArrayBlockingQueue<>(count);
      final var elements = IntStream.range(0, count).boxed().toList();
      // when
      CompletableActorFuture.traverseIgnoring(
              elements,
              i -> {
                list.add(i);
                return CompletableActorFuture.completed();
              },
              EXECUTOR)
          .join();
      // then
      assertThat(list).containsExactlyElementsOf(elements);
    }

    @Test
    public void shouldStopAndReturnErrorIfAFutureFails() {
      // given
      final var map = new ConcurrentHashMap<>();
      // when
      final var future =
          CompletableActorFuture.traverseIgnoring(
              List.of(1, 2, 3),
              i -> {
                if (i % 2 == 0) {
                  return CompletableActorFuture.completedExceptionally(
                      new RuntimeException("Expected"));
                }
                map.put(i, i);
                return CompletableActorFuture.completed();
              },
              EXECUTOR);
      // then
      assertThat(future)
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withMessageContaining("Expected");
      // does not contain 3 as the computation is not spawned
      assertThat(map.keySet()).containsExactly(1);
    }
  }

  @Nested
  class ThrowingCallback {
    @Test
    void shouldNotifyRemainingCallbacksWhenCallbackThrowsError() {
      // given
      final var future = new CompletableActorFuture<Integer>();
      final var notified = new AtomicReference<Integer>();
      future.onComplete(
          (value, error) -> {
            throw new AssertionError("callback failure");
          },
          Runnable::run);
      future.onComplete((value, error) -> notified.set(value), Runnable::run);

      // when
      future.complete(1);

      // then
      assertThat(notified).hasValue(1);
    }

    @Test
    void shouldNotThrowCallbackFailureToCompleter() {
      // given
      final var future = new CompletableActorFuture<Integer>();
      future.onComplete(
          (value, error) -> {
            throw new RuntimeException("callback failure");
          },
          Runnable::run);

      // when
      final var thrown = catchThrowable(() -> future.complete(1));

      // then
      assertThat(thrown).isNull();
      assertThat(future).succeedsWithin(Duration.ZERO).isEqualTo(1);
    }

    @Test
    void shouldWakeBlockedWaiter() {
      // given
      final var future = new CompletableActorFuture<Integer>();
      future.onComplete(
          (value, error) -> {
            throw new RuntimeException("callback failure");
          },
          Runnable::run);
      final var waiter = new Thread(future::join);
      waiter.setDaemon(true);
      waiter.start();
      try {
        Awaitility.await("waiter blocks on the future")
            .until(() -> waiter.getState() == State.TIMED_WAITING);

        // when
        future.complete(1);

        // then
        Awaitility.await("waiter is woken up").until(() -> !waiter.isAlive());
      } finally {
        waiter.interrupt();
      }
    }
  }

  @Nested
  class FailingContinuation {
    @Test
    void shouldNotThrowExecutorRejectionWhenRegisteredOnCompletedFuture() {
      // given
      final var future = CompletableActorFuture.completed(1);

      // when
      final var thrown =
          catchThrowable(
              () ->
                  future.onComplete(
                      (value, error) -> {},
                      task -> {
                        throw new RejectedExecutionException("executor is shut down");
                      }));

      // then
      assertThat(thrown).isNull();
    }

    @Test
    void shouldFailChainedFutureWhenExecutorRejects() {
      // given
      final var future = CompletableActorFuture.completed(1);

      // when
      final var next =
          future.andThen(value -> CompletableActorFuture.completed(2), rejectingExecutor());

      // then
      assertThat(next)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .havingCause()
          .isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    void shouldFailChainedFutureWhenExecutorRejectsItsResult() {
      // given
      final var future = CompletableActorFuture.completed(1);
      final var accepted = new AtomicBoolean();
      final Executor executor =
          task -> {
            if (!accepted.compareAndSet(false, true)) {
              throw new RejectedExecutionException("executor is shut down");
            }
            task.run();
          };

      // when
      final var next = future.andThen(value -> CompletableActorFuture.completed(2), executor);

      // then
      assertThat(next)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .havingCause()
          .isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    void shouldFailAppliedFutureWhenMappingThrowsError() {
      // given
      final var future = CompletableActorFuture.completed(1);

      // when
      final var next =
          future.thenApply(
              value -> {
                throw new AssertionError("mapping failure");
              },
              Runnable::run);

      // then
      assertThat(next)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .havingRootCause()
          .isInstanceOf(AssertionError.class);
    }

    @Test
    void shouldFailChainedFutureWhenContinuationThrowsError() {
      // given
      final var future = CompletableActorFuture.completed(1);

      // when
      final ActorFuture<Integer> next =
          future.andThen(
              value -> {
                throw new AssertionError("continuation failure");
              },
              Runnable::run);

      // then
      assertThat(next)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .havingRootCause()
          .isInstanceOf(AssertionError.class);
    }

    @Test
    void shouldFailAppliedFutureWhenExecutorThrowsError() {
      // given
      final var future = CompletableActorFuture.completed(1);

      // when
      final var next =
          future.thenApply(
              value -> value + 1,
              task -> {
                throw new AssertionError("executor failure");
              });

      // then
      assertThat(next)
          .failsWithin(Duration.ZERO)
          .withThrowableThat()
          .havingCause()
          .isInstanceOf(AssertionError.class);
    }

    private static Executor rejectingExecutor() {
      return task -> {
        throw new RejectedExecutionException("executor is shut down");
      };
    }
  }

  @Nested
  public class Callbacks {

    @Test
    void shouldNotifySingleCallback() {
      // given
      final var future = new CompletableActorFuture<String>();
      final var received = new ArrayList<String>();
      future.onComplete((value, error) -> received.add(value), Runnable::run);

      // when
      future.complete("done");

      // then
      assertThat(received).containsExactly("done");
      assertThat(future.pendingCallbackCount()).isZero();
    }

    @Test
    void shouldNotifyAllCallbacksInRegistrationOrder() {
      // given
      final var future = new CompletableActorFuture<String>();
      final var order = new ArrayList<Integer>();
      for (int i = 0; i < 5; i++) {
        final int index = i;
        future.onComplete((value, error) -> order.add(index), Runnable::run);
      }
      assertThat(future.pendingCallbackCount()).isEqualTo(5);

      // when
      future.complete("done");

      // then
      assertThat(order).containsExactly(0, 1, 2, 3, 4);
      assertThat(future.pendingCallbackCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 6, 7, 50})
    void shouldNotifyCallbacksInRegistrationOrderAcrossRepresentations(final int count) {
      // given
      final var future = new CompletableActorFuture<String>();
      final var order = new ArrayList<Integer>();
      for (int i = 0; i < count; i++) {
        final int index = i;
        future.onComplete((value, error) -> order.add(index), Runnable::run);
      }
      assertThat(future.pendingCallbackCount()).isEqualTo(count);

      // when
      future.complete("done");

      // then
      assertThat(order).containsExactlyElementsOf(IntStream.range(0, count).boxed().toList());
      assertThat(future.pendingCallbackCount()).isZero();
    }

    @Test
    void shouldNotifyCallbackAddedByCallback() {
      // given
      final var future = new CompletableActorFuture<String>();
      final var received = new ArrayList<String>();
      future.onComplete(
          (value, error) -> future.onComplete((v, e) -> received.add(v), Runnable::run),
          Runnable::run);

      // when
      future.complete("done");

      // then
      assertThat(received).containsExactly("done");
    }

    @Test
    void shouldAcceptCallbacksAfterReuse() {
      // given
      final var future = new CompletableActorFuture<String>();
      future.onComplete((value, error) -> {}, Runnable::run);
      future.close();
      future.setAwaitingResult();
      final var received = new ArrayList<String>();

      // when
      future.onComplete((value, error) -> received.add(value), Runnable::run);
      future.complete("again");

      // then
      assertThat(received).containsExactly("again");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 7})
    void shouldNotifyRemainingCallbacksWhenOneThrows(final int others) {
      // given -- a throwing callback registered first, as onComplete without an executor runs the
      // consumer on the completing thread
      final var future = new CompletableActorFuture<String>();
      final var notified = new AtomicInteger();
      future.onComplete(
          (value, error) -> {
            throw new IllegalStateException("callback failed");
          },
          Runnable::run);
      for (int i = 0; i < others; i++) {
        future.onComplete((value, error) -> notified.incrementAndGet(), Runnable::run);
      }

      // when
      future.complete("done");

      // then
      assertThat(notified).hasValue(others);
      assertThat(future.pendingCallbackCount()).isZero();
    }
  }

  @Nested
  public class BlockingGet {

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1, 0})
    @Timeout(5)
    void shouldTimeOutImmediatelyForNonpositiveTimeout(final long timeout) {
      // given
      final var future = new CompletableActorFuture<String>();

      for (final var unit : TimeUnit.values()) {
        // when
        final var thrown = catchThrowable(() -> future.get(timeout, unit));

        // then
        assertThat(thrown).as("timeout %s %s", timeout, unit).isInstanceOf(TimeoutException.class);
      }
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1, 0})
    void shouldReturnCompletedResultForNonpositiveTimeout(final long timeout) throws Exception {
      // given
      final var future = CompletableActorFuture.completed("done");

      for (final var unit : TimeUnit.values()) {
        // when
        final var result = future.get(timeout, unit);

        // then
        assertThat(result).as("timeout %s %s", timeout, unit).isEqualTo("done");
      }
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1, 0})
    void shouldReturnCompletedFailureForNonpositiveTimeout(final long timeout) {
      // given
      final var failure = new IllegalStateException("failed");
      final var future = CompletableActorFuture.completedExceptionally(failure);

      for (final var unit : TimeUnit.values()) {
        // when
        final var thrown = catchThrowable(() -> future.get(timeout, unit));

        // then
        assertThat(thrown)
            .as("timeout %s %s", timeout, unit)
            .isInstanceOf(ExecutionException.class)
            .hasCause(failure);
      }
    }

    @Test
    @Timeout(30)
    void shouldWaitForCompletionWithMaxValueTimeout() throws Exception {
      // given
      final var future = new CompletableActorFuture<String>();
      final Future<String> waiter =
          EXECUTOR.submit(() -> future.get(Long.MAX_VALUE, TimeUnit.SECONDS));
      Awaitility.await("waiter registered its latch callback")
          .until(() -> future.pendingCallbackCount() == 1);

      // when
      future.complete("done");

      // then
      assertThat(waiter.get(10, TimeUnit.SECONDS)).isEqualTo("done");
    }

    @Test
    @Timeout(30)
    void shouldWakeUpWaiterWhenAnotherCallbackThrows() throws Exception {
      // given -- a throwing callback registered before the waiter's latch callback
      final var future = new CompletableActorFuture<String>();
      future.onComplete(
          (value, error) -> {
            throw new IllegalStateException("callback failed");
          },
          Runnable::run);
      final Future<String> waiter = EXECUTOR.submit(() -> future.get(1, TimeUnit.MINUTES));
      Awaitility.await("waiter registered its latch callback")
          .until(() -> future.pendingCallbackCount() == 2);

      // when
      future.complete("done");

      // then
      assertThat(waiter.get(10, TimeUnit.SECONDS)).isEqualTo("done");
    }

    @Test
    void shouldNotRetainCallbacksForRepeatedTimeouts() {
      // given
      final var future = new CompletableActorFuture<String>();

      // when
      for (int i = 0; i < 100; i++) {
        assertThatThrownBy(() -> future.get(1, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
      }

      // then
      assertThat(future.pendingCallbackCount()).isLessThanOrEqualTo(1);
    }

    @Test
    void shouldNotRetainCallbacksForInterruptedWaits() {
      // given
      final var future = new CompletableActorFuture<String>();

      // when
      for (int i = 0; i < 100; i++) {
        Thread.currentThread().interrupt();
        assertThatThrownBy(() -> future.get(1, TimeUnit.MINUTES))
            .isInstanceOf(InterruptedException.class);
      }

      // then
      assertThat(future.pendingCallbackCount()).isLessThanOrEqualTo(1);
    }

    @Test
    void shouldNotRetainCallbacksWhenWaitersRaceToInstallLatch() throws Exception {
      // given
      final var threads = 8;
      final var barrier = new CyclicBarrier(threads);
      final var executor = Executors.newFixedThreadPool(threads);
      try {
        for (int round = 0; round < 200; round++) {
          final var future = new CompletableActorFuture<String>();

          // when all waiters hit the not yet existing latch at the same time
          final var waiters =
              IntStream.range(0, threads)
                  .mapToObj(
                      i ->
                          executor.submit(
                              () -> {
                                barrier.await();
                                assertThatThrownBy(() -> future.get(1, TimeUnit.MILLISECONDS))
                                    .isInstanceOf(TimeoutException.class);
                                return null;
                              }))
                  .toList();
          for (final var waiter : waiters) {
            waiter.get(30, TimeUnit.SECONDS);
          }

          // then
          assertThat(future.pendingCallbackCount()).isLessThanOrEqualTo(1);
        }
      } finally {
        executor.shutdownNow();
      }
    }

    @Test
    void shouldWakeUpAllWaitersOnCompletion() throws Exception {
      // given
      final var future = new CompletableActorFuture<String>();
      final var executor = Executors.newFixedThreadPool(3);
      try {
        final var waiters =
            IntStream.range(0, 3)
                .mapToObj(i -> executor.submit(() -> future.get(10, TimeUnit.SECONDS)))
                .toList();

        // when
        future.complete("done");

        // then
        for (final var waiter : waiters) {
          assertThat(waiter.get(10, TimeUnit.SECONDS)).isEqualTo("done");
        }
      } finally {
        executor.shutdownNow();
      }
    }

    @Test
    void shouldWaitAgainAfterFutureIsReused() throws Exception {
      // given
      final var future = new CompletableActorFuture<String>();
      future.complete("first");
      assertThat(future.get()).isEqualTo("first");
      future.close();
      future.setAwaitingResult();
      assertThatThrownBy(() -> future.get(1, TimeUnit.MILLISECONDS))
          .isInstanceOf(TimeoutException.class);

      // when
      final var executor = Executors.newSingleThreadExecutor();
      try {
        final var waiter = executor.submit(() -> future.get(10, TimeUnit.SECONDS));
        future.complete("second");

        // then
        assertThat(waiter.get(10, TimeUnit.SECONDS)).isEqualTo("second");
      } finally {
        executor.shutdownNow();
      }
    }
  }

  @Nested
  public class ConcurrentRegistration {

    private static final int ROUNDS = 5_000;
    private static final int REGISTRARS = 4;

    @Test
    @Timeout(120)
    void shouldRunEveryCallbackExactlyOnceWhenRegisteringWhileCompleting() throws Exception {
      final var executor = Executors.newFixedThreadPool(REGISTRARS + 1);
      try {
        for (int round = 0; round < ROUNDS; round++) {
          // given
          final var future = new CompletableActorFuture<String>();
          final var barrier = new CyclicBarrier(REGISTRARS + 1);
          final var runs = new AtomicInteger[REGISTRARS * 3];
          for (int i = 0; i < runs.length; i++) {
            runs[i] = new AtomicInteger();
          }

          // when registrars and the completing thread start at the same time
          final var tasks = new ArrayList<Future<?>>();
          for (int r = 0; r < REGISTRARS; r++) {
            final int registrar = r;
            tasks.add(
                executor.submit(
                    () -> {
                      barrier.await();
                      for (int i = 0; i < 3; i++) {
                        final var counter = runs[registrar * 3 + i];
                        future.onComplete(
                            (value, error) -> counter.incrementAndGet(), Runnable::run);
                      }
                      return null;
                    }));
          }
          tasks.add(
              executor.submit(
                  () -> {
                    barrier.await();
                    future.complete("done");
                    return null;
                  }));
          for (final var task : tasks) {
            task.get(30, TimeUnit.SECONDS);
          }

          // then
          assertThat(runs).extracting(AtomicInteger::get).containsOnly(1);
        }
      } finally {
        executor.shutdownNow();
      }
    }

    @Test
    @Timeout(120)
    void shouldReleaseEveryBlockingWaiterWhenWaitingWhileCompleting() throws Exception {
      final var executor = Executors.newFixedThreadPool(REGISTRARS + 1);
      try {
        for (int round = 0; round < ROUNDS; round++) {
          // given
          final var future = new CompletableActorFuture<String>();
          final var barrier = new CyclicBarrier(REGISTRARS + 1);

          // when waiters and the completing thread start at the same time
          final var waiters = new ArrayList<Future<String>>();
          for (int r = 0; r < REGISTRARS; r++) {
            waiters.add(
                executor.submit(
                    () -> {
                      barrier.await();
                      return future.get(30, TimeUnit.SECONDS);
                    }));
          }
          final var completer =
              executor.submit(
                  () -> {
                    barrier.await();
                    future.complete("done");
                    return null;
                  });
          completer.get(30, TimeUnit.SECONDS);

          // then no waiter is stuck until its timeout
          for (final var waiter : waiters) {
            assertThat(waiter.get(5, TimeUnit.SECONDS)).isEqualTo("done");
          }
        }
      } finally {
        executor.shutdownNow();
      }
    }
  }
}
