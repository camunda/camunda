/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.future;

import static io.camunda.zeebe.util.Nulls.uncheckedCastToNonNull;
import static io.camunda.zeebe.util.Unit.unit;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.ActorTask;
import io.camunda.zeebe.scheduler.ActorThread;
import io.camunda.zeebe.scheduler.FutureUtil;
import io.camunda.zeebe.util.Loggers;
import io.camunda.zeebe.util.error.FatalErrorHandler;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Completable future implementation that is garbage free and reusable */
public final class CompletableActorFuture<V extends @Nullable Object> implements ActorFuture<V> {
  private static final FatalErrorHandler FATAL_ERROR_HANDLER =
      FatalErrorHandler.withLogger(Loggers.ACTOR_LOGGER);
  private static final VarHandle STATE;

  private static final VarHandle CALLBACKS;
  private static final VarHandle COMPLETION_LATCH;

  private static final int AWAITING_RESULT = 1;
  private static final int COMPLETING = 2;
  private static final int COMPLETED = 3;
  private static final int COMPLETED_EXCEPTIONALLY = 4;
  private static final int CLOSED = 5;

  static {
    try {
      final var lookup = MethodHandles.lookup();
      STATE = lookup.findVarHandle(CompletableActorFuture.class, "state", int.class);
      CALLBACKS = lookup.findVarHandle(CompletableActorFuture.class, "callbacks", Object.class);
      COMPLETION_LATCH =
          lookup.findVarHandle(
              CompletableActorFuture.class, "completionLatch", CountDownLatch.class);
    } catch (final ReflectiveOperationException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }

  private long completedAt;
  private @Nullable V value;
  private @Nullable String failure;
  private @Nullable Throwable failureCause;

  // Futures are almost always awaited by at most one callback (andThen, thenApply,
  // runOnCompletion), so this is null for none, the callback itself for one, and only for two or
  // more a Callbacks value. Nothing is allocated until a second callback is added. See
  // #addBlockedCallback and #notifyAllBlocked for the concurrency contract.
  @SuppressFBWarnings(
      value = {"UWF_UNWRITTEN_FIELD", "NP_UNWRITTEN_FIELD"},
      justification = "Written using CALLBACKS")
  private volatile @Nullable Object callbacks;

  @SuppressFBWarnings(
      value = "UWF_UNWRITTEN_FIELD",
      justification = "Written using COMPLETION_LATCH")
  private volatile @Nullable CountDownLatch completionLatch;

  private volatile int state = CLOSED;

  public CompletableActorFuture() {
    setAwaitingResult();
  }

  private CompletableActorFuture(final V value) {
    this.value = value;
    completedAt = System.nanoTime();
    state = COMPLETED;
  }

  private CompletableActorFuture(final Throwable throwable) {
    ensureValidThrowable(throwable);
    failure = throwable.getMessage();
    failureCause = throwable;
    completedAt = System.nanoTime();
    state = COMPLETED_EXCEPTIONALLY;
  }

  private void ensureValidThrowable(final @Nullable Throwable throwable) {
    if (throwable == null) {
      throw new NullPointerException("Throwable must not be null.");
    }
  }

  public void setAwaitingResult() {
    state = AWAITING_RESULT;
  }

  public static CompletableActorFuture<Void> completed() {
    return CompletableActorFuture.completed(unit());
  }

  public static <V extends @Nullable Object> CompletableActorFuture<V> completed(final V result) {
    return new CompletableActorFuture<>(result); // cast for null result
  }

  public static <V extends @Nullable Object> CompletableActorFuture<V> completedExceptionally(
      final Throwable throwable) {
    return new CompletableActorFuture<>(throwable);
  }

  /**
   * Traverse the provided collection sequentially, applying the provided function making sure that
   * the futures are started sequentially: When one computation completes, the next starts after it.
   *
   * @param collection To traverse to use as input for the function
   * @param function The computation to execute for each element of the collection
   * @return a Void future that will complete successfully if all Futures started complete
   *     successfully. if one future returns an error, the computation is stopped (the rest of the
   *     Future will not be started) and the error is returned
   */
  public static <A> ActorFuture<Void> traverseIgnoring(
      final Collection<A> collection,
      final Function<A, ActorFuture<Void>> function,
      final Executor executor) {
    ActorFuture<Void> future = completed();
    for (final A a : collection) {
      future = future.andThen(unused -> function.apply(a), executor);
    }
    return future;
  }

  /**
   * Executes a supplier that provides an {@code ActorFuture} and catches any synchronous
   * exceptions, wrapping them in the returned future.
   *
   * @param <A> The type of the result provided by the {@code ActorFuture}.
   * @param supplier A supplier that provides an {@code ActorFuture}.
   * @return The {@code ActorFuture} provided by the supplier, or an exceptionally-completed {@code
   *     ActorFuture} if an exception was thrown by the supplier.
   */
  public static <A> ActorFuture<A> catching(final Supplier<ActorFuture<A>> supplier) {
    try {
      return supplier.get();
    } catch (final Throwable e) {
      return CompletableActorFuture.completedExceptionally(e);
    }
  }

  @Override
  public boolean cancel(final boolean mayInterruptIfRunning) {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean isCancelled() {
    return false;
  }

  @Override
  public boolean isDone() {
    final int state = this.state;
    return state == COMPLETED || state == COMPLETED_EXCEPTIONALLY;
  }

  @Override
  public V get() throws ExecutionException, InterruptedException {
    try {
      return get(Integer.MAX_VALUE, TimeUnit.MILLISECONDS);
    } catch (final TimeoutException e) {
      throw new RuntimeException(e);
    }
  }

  @Override
  public V get(final long timeout, final TimeUnit unit)
      throws ExecutionException, TimeoutException, InterruptedException {
    if (ActorThread.current() != null) {
      if (!isDone()) {
        throw new IllegalStateException(
            "Actor call get() on future which has not completed. "
                + "Actors must be non-blocking. Use actor.runOnCompletion().");
      }
    } else {
      // blocking get for non-actor threads; track the budget relative to the start instead of
      // adding it to System.nanoTime(), as a deadline overflows for timeouts near Long.MAX_VALUE
      long remainingNanos = unit.toNanos(timeout);
      long lastCheck = System.nanoTime();

      while (!isDone()) {
        if (remainingNanos <= 0) {
          throw new TimeoutException("Timeout after: " + timeout + " " + unit);
        }

        final var latch = completionLatch();
        if (!isDone() && !latch.await(remainingNanos, TimeUnit.NANOSECONDS) && !isDone()) {
          throw new TimeoutException("Timeout after: " + timeout + " " + unit);
        }

        final long now = System.nanoTime();
        remainingNanos -= now - lastCheck;
        lastCheck = now;
      }
    }

    if (isCompletedExceptionally()) {
      throw new ExecutionException(failure, failureCause);
    } else {
      // value is set by complete() before this state is reachable
      return uncheckedCastToNonNull(value);
    }
  }

  public boolean isAwaitingResult() {
    return state == AWAITING_RESULT;
  }

  @Override
  public void complete(final V value) {
    if (STATE.compareAndSet(this, AWAITING_RESULT, COMPLETING)) {
      this.value = value;
      state = COMPLETED;
      completedAt = System.nanoTime();
      notifyAllBlocked();
    } else {
      final String err =
          "Cannot complete future, the future is already completed "
              + (state == COMPLETED_EXCEPTIONALLY
                  ? ("exceptionally with " + failure + " ")
                  : " with value " + value);

      throw new IllegalStateException(err);
    }
  }

  @Override
  public void completeExceptionally(final @Nullable String failure, final Throwable throwable) {
    // important for other actors that consume this by #runOnCompletion
    ensureValidThrowable(throwable);

    if (STATE.compareAndSet(this, AWAITING_RESULT, COMPLETING)) {
      this.failure = failure;
      failureCause = throwable;
      completedAt = System.nanoTime();
      state = COMPLETED_EXCEPTIONALLY;
      notifyAllBlocked();
    } else {
      final String err =
          "Cannot complete future, the future is already completed "
              + (state == COMPLETED_EXCEPTIONALLY
                  ? ("exceptionally with '" + failure + "' ")
                  : " with value " + value);
      throw new IllegalStateException(err, throwable);
    }
  }

  @Override
  public void completeExceptionally(final Throwable throwable) {
    ensureValidThrowable(throwable);
    completeExceptionally(throwable.getMessage(), throwable);
  }

  @Override
  public V join() {
    return FutureUtil.join(this);
  }

  @Override
  public V join(final long timeout, final TimeUnit timeUnit) {
    return FutureUtil.join(this, timeout, timeUnit);
  }

  @Override
  public void block(final ActorTask onCompletion) {
    addBlockedCallback((resIgnore, errorIgnore) -> onCompletion.tryWakeup());
  }

  @Override
  public void onComplete(final BiConsumer<V, @Nullable Throwable> consumer) {
    if (ActorThread.isCalledFromActorThread()) {
      final ActorControl actorControl = ActorControl.current();
      actorControl.runOnCompletion(this, consumer);
    } else {
      // We don't reject this because, this is useful for tests. But the warning is a reminder not
      // to use this in production code.
      Loggers.ACTOR_LOGGER.warn(
          """
              [PotentiallyBlocking] No executor provided for ActorFuture#onComplete callback for {}.\
               This could block the actor that completes the future.\
               Use onComplete(consumer, executor) instead.""",
          consumer.getClass().getName());
      onComplete(consumer, Runnable::run);
    }
  }

  @Override
  public void onComplete(
      final BiConsumer<V, @Nullable Throwable> consumer, final Executor executor) {
    // There is a possible race condition that the future is completed before adding the consumer to
    // blockedCallBacks. Then the consumer will never get executed. To ensure that the
    // consumer is executed we check if the future is done, and trigger the consumer. However, if
    // future is completed after adding the consumer to the blockedCallBacks, but before the next
    // isDone is called the consumer might be triggered twice. To ensure exactly once execution, we
    // use the AtomicBoolean executedOnce. Since this method is not usually called from any actor,
    // this extra overhead would be acceptable.

    final AtomicBoolean executedOnce = new AtomicBoolean(false);
    final BiConsumer<V, @Nullable Throwable> checkedConsumer =
        (res, error) ->
            executor.execute(
                () -> {
                  if (executedOnce.compareAndSet(false, true)) {
                    consumer.accept(res, error);
                  }
                });

    if (!isDone()) {
      // If future is already completed, blockedCallbacks are not notified again. So there is no
      // need to add the consumer.
      addBlockedCallback(checkedConsumer);
    }

    // Do not replace the following if(isDone()) with an else. The future might be completed after
    // the previous isDone() check.
    if (isDone()) {
      // Due to happens-before order guarantee between write to volatile field state and
      // non-volatile fields value and failureCause, we can read value and failureCause without
      // locks.
      notifyCallback(checkedConsumer);
    }
  }

  @Override
  public boolean isCompletedExceptionally() {
    return state == COMPLETED_EXCEPTIONALLY;
  }

  @Override
  public Throwable getException() {
    if (!isCompletedExceptionally()) {
      throw new IllegalStateException(
          "Cannot call getException(); future is not completed exceptionally.");
    }

    return uncheckedCastToNonNull(failureCause);
  }

  @Override
  public <U extends @Nullable Object> ActorFuture<U> andThen(
      final Supplier<ActorFuture<U>> next, final Executor executor) {
    return andThen(
        ignored -> {
          try {
            return next.get();
          } catch (final Exception e) {
            return CompletableActorFuture.completedExceptionally(e);
          }
        },
        executor);
  }

  @Override
  public <U extends @Nullable Object> ActorFuture<U> andThen(
      final Function<V, ActorFuture<U>> next, final Executor executor) {
    return andThen(
        (v, err) -> {
          if (err != null) {
            return CompletableActorFuture.completedExceptionally(err);
          } else {
            try {
              return next.apply(v);
            } catch (final Exception e) {
              return CompletableActorFuture.completedExceptionally(e);
            }
          }
        },
        executor);
  }

  @Override
  public <U extends @Nullable Object> ActorFuture<U> andThen(
      final BiFunction<V, @Nullable Throwable, ActorFuture<U>> next, final Executor executor) {
    final ActorFuture<U> nextFuture = new CompletableActorFuture<>();
    continueOn(
        this,
        (thisResult, thisError) -> {
          try {
            final var future = next.apply(thisResult, thisError);
            continueOn(future, nextFuture, executor, nextFuture);
          } catch (final Throwable e) {
            FATAL_ERROR_HANDLER.handleError(e);
            nextFuture.completeExceptionally(e);
          }
        },
        executor,
        nextFuture);
    return nextFuture;
  }

  @Override
  public <U extends @Nullable Object> ActorFuture<U> thenApply(
      final Function<V, U> next, final Executor executor) {
    final ActorFuture<U> nextFuture = new CompletableActorFuture<>();
    continueOn(
        this,
        (value, error) -> {
          if (error != null) {
            nextFuture.completeExceptionally(error);
            return;
          }

          try {
            nextFuture.complete(next.apply(value));
          } catch (final Throwable e) {
            FATAL_ERROR_HANDLER.handleError(e);
            nextFuture.completeExceptionally(new CompletionException(e));
          }
        },
        executor,
        nextFuture);
    return nextFuture;
  }

  /** Fails the dependent future if the executor rejects the continuation. */
  private static <T extends @Nullable Object> void continueOn(
      final ActorFuture<T> source,
      final BiConsumer<T, @Nullable Throwable> continuation,
      final Executor executor,
      final ActorFuture<?> dependent) {
    source.onComplete(
        (value, error) -> {
          try {
            executor.execute(() -> continuation.accept(value, error));
          } catch (final Throwable e) {
            FATAL_ERROR_HANDLER.handleError(e);
            dependent.completeExceptionally(e);
          }
        },
        Runnable::run);
  }

  @Override
  public <U extends @Nullable Object> ActorFuture<U> thenApply(final Function<V, U> next) {
    if (ActorThread.isCalledFromActorThread()) {
      final ActorControl actorControl = ActorControl.current();
      return thenApply(next, actorControl);
    } else {
      // We don't reject this because, this is useful for tests. But the warning is a reminder not
      // to use this in production code.
      Loggers.ACTOR_LOGGER.warn(
          """
              [PotentiallyBlocking] No executor provided for ActorFuture#thenApply method at {}.\
               This could block the actor that completes the future.\
               Use thenApply(consumer, executor) instead.""",
          next.getClass().getName());
      return thenApply(next, Runnable::run);
    }
  }

  /**
   * Returns a latch that is counted down the next time the future completes or is closed. The latch
   * is shared by all blocking waiters, so abandoned waits (timeouts, interrupts) do not retain
   * anything on a future that stays pending.
   *
   * <p>Invariant: the thread that installed a latch registers the callback that counts it down, or
   * counts it down itself if the future is already done.
   */
  private CountDownLatch completionLatch() {
    var current = completionLatch;
    while (current == null || current.getCount() == 0) {
      final var fresh = new CountDownLatch(1);
      // Only the thread that installs the latch registers its callback, so a lost race leaves
      // nothing behind on the future. Waiters that pick up the latch before the callback is
      // registered are released by the isDone() check below or by the callback itself.
      if (COMPLETION_LATCH.compareAndSet(this, current, fresh)) {
        addBlockedCallback((ignoredValue, ignoredError) -> fresh.countDown());
        // the future may have been completed before the callback was added, in which case the
        // callback will not be notified anymore
        if (isDone()) {
          fresh.countDown();
        }
        return fresh;
      }
      current = completionLatch;
    }
    return current;
  }

  /** Visible for testing: the number of callbacks waiting for this future to complete. */
  int pendingCallbackCount() {
    return switch (callbacks) {
      case null -> 0;
      case Callbacks<?> several -> several.size();
      default -> 1;
    };
  }

  /**
   * Registers a callback to be run by the next {@link #notifyAllBlocked()}.
   *
   * <p>The CAS is the point where the callback becomes visible to a notifier, and it always targets
   * the field of this future, never a value that a notifier has already detached. A concurrent
   * notifier therefore either detaches the callback together with the ones already registered, or
   * it stays registered for the notifier's next pass. A lost CAS discards the new value and starts
   * over from the current one, as the published values are never modified.
   *
   * <p>A callback registered after the last pass of a notifier is never run by it. Callers that
   * register on a future which may complete concurrently must check {@link #isDone()} after
   * registering, as {@link #onComplete(BiConsumer, Executor)} and {@link #completionLatch()} do.
   */
  @SuppressWarnings("unchecked")
  private void addBlockedCallback(final BiConsumer<V, @Nullable Throwable> callback) {
    Object current;
    Object next;
    do {
      current = callbacks;
      next =
          switch (current) {
            case null -> callback;
            case Callbacks<?> several -> ((Callbacks<V>) several).add(callback);
            default -> Callbacks.of((BiConsumer<V, @Nullable Throwable>) current, callback);
          };
    } while (!CALLBACKS.compareAndSet(this, current, next));
  }

  @SuppressWarnings("unchecked")
  private void notifyAllBlocked() {
    // The callbacks are detached atomically, so they are only reachable from this thread. Callbacks
    // added by other callbacks, or concurrently by other threads, start a new value that is picked
    // up by the next iteration. A plain read decides whether the atomic swap is needed at all.
    while (callbacks != null) {
      switch (CALLBACKS.getAndSet(this, null)) {
        case null -> {}
        case Callbacks<?> several -> ((Callbacks<V>) several).run(value, failureCause);
        case Object single -> notifyCallback((BiConsumer<V, @Nullable Throwable>) single);
      }
    }
  }

  private void notifyCallback(final BiConsumer<V, @Nullable Throwable> callback) {
    notifyCallback(callback, value, failureCause);
  }

  static <V extends @Nullable Object> void notifyCallback(
      final BiConsumer<V, @Nullable Throwable> callback,
      final @Nullable V value,
      final @Nullable Throwable error) {
    try {
      callback.accept(value, error);
    } catch (final Throwable e) {
      FATAL_ERROR_HANDLER.handleError(e);
      Loggers.ACTOR_LOGGER.error("Uncaught exception in a callback of a completed future", e);
    }
  }

  /** future is reusable after close */
  public boolean close() {
    final int prevState = (int) STATE.getAndSet(this, CLOSED);

    if (prevState != CLOSED) {
      value = null;
      failure = null;
      failureCause = null;
      notifyAllBlocked();
    }

    return prevState != CLOSED;
  }

  public boolean isClosed() {
    return state == CLOSED;
  }

  public void completeWith(final CompletableActorFuture<V> otherFuture) {
    if (!otherFuture.isDone()) {
      throw new IllegalArgumentException(
          "Future is not completed, can't complete this future with uncompleted future.");
    }

    if (otherFuture.isCompletedExceptionally()) {
      completeExceptionally(requireNonNull(otherFuture.failureCause));
    } else {
      // value is set by complete() before this state is reachable
      complete(uncheckedCastToNonNull(otherFuture.value));
    }
  }

  @Override
  public String toString() {
    return "CompletableActorFuture{"
        + (isDone()
            ? (state == COMPLETED ? "value= " + value : "failure= " + failureCause)
            : " not completed (state " + state + ")")
        + "}";
  }

  public long getCompletedAt() {
    return completedAt;
  }
}
