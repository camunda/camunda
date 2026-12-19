/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.future;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jetbrains.lincheck.Lincheck;
import org.jetbrains.lincheck.LincheckSettings;
import org.jetbrains.lincheck.datastructures.Operation;
import org.jetbrains.lincheck.datastructures.Validate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * Model checks {@link CompletableActorFuture} with Lincheck under concurrent callback registration,
 * reentrant registration, completion, and blocking {@link CompletableActorFuture#get()} waits.
 *
 * <p>Operations in the generated scenarios return nothing because callback execution order under
 * concurrent registration is not fixed by a single sequential spec; {@link #validate()} checks the
 * invariants that must hold once all threads finish. Blocking {@link CompletableActorFuture#get()}
 * waits are model-checked with {@link Lincheck#runConcurrentTest(int, Runnable)} so that a
 * completer always runs alongside the waiters and any missed wakeup surfaces as a deadlock.
 */
// Lincheck instruments classes in the whole JVM while it runs
@Isolated
public final class CompletableActorFutureLincheckTest {

  private static final Integer VALUE = 42;
  private static final RuntimeException FAILURE = new RuntimeException("failed");

  private final CompletableActorFuture<Integer> future = new CompletableActorFuture<>();
  private final ConcurrentLinkedQueue<CallbackRecord> registered = new ConcurrentLinkedQueue<>();
  private final AtomicInteger completions = new AtomicInteger();

  @Operation
  public void onComplete() {
    registerCallback(future, registered);
  }

  /** Registers a callback that itself registers another callback when notified. */
  @Operation
  public void onCompleteReentrant() {
    final var outer = new CallbackRecord();
    registered.add(outer);
    future.onComplete(
        (value, error) -> {
          outer.record(value, error);
          registerCallback(future, registered);
        },
        Runnable::run);
  }

  @Operation(runOnce = true)
  public void complete() {
    try {
      future.complete(VALUE);
      completions.incrementAndGet();
    } catch (final IllegalStateException ignored) {
      // already completed by another thread
    }
  }

  @Operation(runOnce = true)
  public void completeExceptionally() {
    try {
      future.completeExceptionally(FAILURE);
      completions.incrementAndGet();
    } catch (final IllegalStateException ignored) {
      // already completed by another thread
    }
  }

  @Validate
  public void validate() {
    final int completedCount = completions.get();
    if (completedCount > 1) {
      throw new AssertionError("Expected at most one completion, but saw " + completedCount);
    }

    if (future.isDone()) {
      if (completedCount != 1) {
        throw new AssertionError(
            "Future is done, expected 1 successful completion but saw " + completedCount);
      }
    } else {
      if (completedCount != 0) {
        throw new AssertionError(
            "Future is not done, expected 0 successful completions but saw " + completedCount);
      }
      for (final var record : registered) {
        if (record.invocations.get() != 0) {
          throw new AssertionError("Callback ran before the future completed");
        }
      }
      future.complete(VALUE);
    }

    final boolean exceptional = future.isCompletedExceptionally();
    final Integer expectedValue = exceptional ? null : VALUE;
    final Throwable expectedError = exceptional ? FAILURE : null;

    // Verify every callback already ran once before close(), so a missed notification cannot be
    // masked by close() draining remaining callbacks.
    assertAllCallbacksRanOnce(registered, expectedValue, expectedError);

    // Closing drains any callback left behind by a late racing onComplete; executedOnce must keep
    // it from firing a second time, and nothing may remain pending afterwards.
    future.close();
    if (future.pendingCallbackCount() != 0) {
      throw new AssertionError(
          "Expected no pending callbacks after close, but found " + future.pendingCallbackCount());
    }
    assertAllCallbacksRanOnce(registered, expectedValue, expectedError);
  }

  @Test
  void shouldNotifyEveryCallbackExactlyOnce() {
    Lincheck.runConcurrentTest(
        modelCheckingSettings(5, 500, 3, 2), CompletableActorFutureLincheckTest.class);
  }

  @Tag("randomized")
  @Test
  void shouldNotifyEveryCallbackExactlyOnceInLargerScenarios() {
    Lincheck.runConcurrentTest(
        modelCheckingSettings(30, 2_000, 3, 3), CompletableActorFutureLincheckTest.class);
  }

  @Test
  void shouldWakeAllBlockingWaitersOnCompletion() {
    Lincheck.runConcurrentTest(
        1_000,
        () -> {
          final var f = new CompletableActorFuture<Integer>();
          assertBothWaitersObserveValue(f);
        });
  }

  @Test
  void shouldWakeAllBlockingWaitersAfterReuse() {
    Lincheck.runConcurrentTest(
        1_000,
        () -> {
          final var f = new CompletableActorFuture<Integer>();
          // Install a completionLatch without blocking, then close and reset so the latch is
          // non-null with count == 0 when the next waiters race to replace it.
          Thread.currentThread().interrupt();
          try {
            f.get(1, TimeUnit.MINUTES);
            throw new AssertionError("Expected InterruptedException while installing latch");
          } catch (final InterruptedException ignored) {
            // expected; interrupt status is now cleared
          } catch (final ExecutionException | TimeoutException e) {
            throw new AssertionError("Unexpected failure while installing latch", e);
          }
          f.close();
          f.setAwaitingResult();

          assertBothWaitersObserveValue(f);
        });
  }

  @Test
  void shouldWakeAllBlockingWaitersOnExceptionalCompletion() {
    Lincheck.runConcurrentTest(
        1_000,
        () -> {
          final var f = new CompletableActorFuture<Integer>();
          final var first = new AtomicReference<Throwable>();
          final var second = new AtomicReference<Throwable>();

          final var waiter1 = new Thread(() -> first.set(getFailure(f)));
          final var waiter2 = new Thread(() -> second.set(getFailure(f)));
          final var completer = new Thread(() -> f.completeExceptionally(FAILURE));

          waiter1.start();
          waiter2.start();
          completer.start();
          joinUnchecked(waiter1);
          joinUnchecked(waiter2);
          joinUnchecked(completer);

          if (first.get() != FAILURE || second.get() != FAILURE) {
            throw new AssertionError(
                "Expected both waiters to observe %s, got %s and %s"
                    .formatted(FAILURE, first.get(), second.get()));
          }
        });
  }

  @Test
  void shouldNotifyWaiterAndCallbacksAcrossArrayToChainTransition() {
    Lincheck.runConcurrentTest(
        1_000,
        () -> {
          final var f = new CompletableActorFuture<Integer>();
          final var records = new ConcurrentLinkedQueue<CallbackRecord>();
          // 5 callbacks sit just below Callbacks.MAX_IN_ARRAY (6), so concurrent registrations and
          // the waiter's latch callback force the InArray -> Chained transition during completion.
          for (int i = 0; i < 5; i++) {
            registerCallback(f, records);
          }

          final var waiterResult = new AtomicReference<Integer>();
          final var registrant =
              new Thread(
                  () -> {
                    registerCallback(f, records);
                    registerCallback(f, records);
                  });
          final var waiter = new Thread(() -> waiterResult.set(getUnchecked(f)));
          final var completer = new Thread(() -> f.complete(VALUE));

          registrant.start();
          waiter.start();
          completer.start();
          joinUnchecked(registrant);
          joinUnchecked(waiter);
          joinUnchecked(completer);

          if (!VALUE.equals(waiterResult.get())) {
            throw new AssertionError(
                "Expected waiter to observe %s, got %s".formatted(VALUE, waiterResult.get()));
          }
          assertAllCallbacksRanOnce(records, VALUE, null);
        });
  }

  private static LincheckSettings modelCheckingSettings(
      final int randomScenarios,
      final int invocationsPerScenario,
      final int threads,
      final int operationsPerThread) {
    return new LincheckSettings()
        .strategy(new LincheckSettings.TestingStrategy.ModelChecking())
        .scenarioGeneration(
            new LincheckSettings.ScenarioGeneration()
                .randomScenarios(randomScenarios)
                .invocationsPerScenario(invocationsPerScenario)
                .threads(threads)
                .operationsPerThread(operationsPerThread)
                .operationsBefore(0)
                .operationsAfter(0));
  }

  private static void assertBothWaitersObserveValue(final CompletableActorFuture<Integer> future) {
    final var first = new AtomicReference<Integer>();
    final var second = new AtomicReference<Integer>();

    final var waiter1 = new Thread(() -> first.set(getUnchecked(future)));
    final var waiter2 = new Thread(() -> second.set(getUnchecked(future)));
    final var completer = new Thread(() -> future.complete(VALUE));

    waiter1.start();
    waiter2.start();
    completer.start();
    joinUnchecked(waiter1);
    joinUnchecked(waiter2);
    joinUnchecked(completer);

    if (!VALUE.equals(first.get()) || !VALUE.equals(second.get())) {
      throw new AssertionError(
          "Expected both waiters to observe %s, got %s and %s"
              .formatted(VALUE, first.get(), second.get()));
    }
  }

  private static void assertAllCallbacksRanOnce(
      final ConcurrentLinkedQueue<CallbackRecord> records,
      final Integer expectedValue,
      final Throwable expectedError) {
    for (final var record : records) {
      final int count = record.invocations.get();
      if (count != 1) {
        throw new AssertionError("Expected callback to run exactly once, but ran " + count);
      }
      if (record.observedValue.get() != expectedValue) {
        throw new AssertionError(
            "Expected callback value %s, but observed %s"
                .formatted(expectedValue, record.observedValue.get()));
      }
      if (record.observedError.get() != expectedError) {
        throw new AssertionError(
            "Expected callback error %s, but observed %s"
                .formatted(expectedError, record.observedError.get()));
      }
    }
  }

  private static void registerCallback(
      final CompletableActorFuture<Integer> future,
      final ConcurrentLinkedQueue<CallbackRecord> records) {
    final var record = new CallbackRecord();
    records.add(record);
    future.onComplete(record::record, Runnable::run);
  }

  private static Integer getUnchecked(final CompletableActorFuture<Integer> future) {
    try {
      return future.get();
    } catch (final ExecutionException | InterruptedException e) {
      throw new AssertionError("Unexpected failure from get()", e);
    }
  }

  private static Throwable getFailure(final CompletableActorFuture<Integer> future) {
    try {
      final var value = future.get();
      throw new AssertionError("Expected ExecutionException, but got value " + value);
    } catch (final ExecutionException e) {
      return e.getCause();
    } catch (final InterruptedException e) {
      throw new AssertionError("Unexpected interrupt from get()", e);
    }
  }

  private static void joinUnchecked(final Thread thread) {
    try {
      thread.join();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while joining thread", e);
    }
  }

  private static final class CallbackRecord {
    private final AtomicInteger invocations = new AtomicInteger();
    private final AtomicReference<Integer> observedValue = new AtomicReference<>();
    private final AtomicReference<Throwable> observedError = new AtomicReference<>();

    private void record(final Integer value, final Throwable error) {
      invocations.incrementAndGet();
      observedValue.set(value);
      observedError.set(error);
    }
  }
}
