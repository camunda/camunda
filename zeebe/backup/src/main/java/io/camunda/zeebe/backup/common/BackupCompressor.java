/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs blocking backup compression (zstd encoding and local staging) on lazily created platform
 * threads, with broker-wide concurrency capped by a shared {@link BackupCompressionBudget}.
 *
 * <p>The caller takes a budget permit before its operation is handed to a worker, so callers
 * waiting for the budget never hold or create a platform thread. The permit belongs to the call's
 * task and is released exactly once, when the task leaves {@code PENDING} or {@code RUNNING}.
 *
 * <p>Platform threads keep native zstd calls from pinning virtual-thread carriers. Each worker
 * joins the {@link ThreadGroup} supplied when it is created, so per-tenant CPU sampling attributes
 * compression to the owning physical tenant even if that group only appears after this compressor
 * was built. Idle workers exit after the keep-alive, so an idle compressor holds no threads.
 *
 * <p>{@link #compress} returns or throws only once its operation has stopped running, including
 * when the caller is interrupted or the compressor is closed, so callers may release the
 * operation's inputs and outputs as soon as it returns. Each call gets its own task:
 *
 * <pre>
 * PENDING ──worker──▶ RUNNING ──▶ DONE
 *    └──caller interrupted / close()──▶ CANCELLED
 * </pre>
 */
public final class BackupCompressor implements AutoCloseable {

  static final Duration DEFAULT_KEEP_ALIVE = Duration.ofSeconds(60);
  private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);
  private static final Logger LOG = LoggerFactory.getLogger(BackupCompressor.class);

  private final BackupCompressionBudget budget;
  private final Supplier<@Nullable ThreadGroup> threadGroupSupplier;
  private final String threadNamePrefix;
  private final AtomicLong createdThreads = new AtomicLong();
  private final ThreadPoolExecutor executor;
  // guarded by itself together with closed, so close() only interrupts threads still waiting
  private final Set<Thread> budgetWaiters = ConcurrentHashMap.newKeySet();
  private volatile boolean closed;

  private BackupCompressor(
      final BackupCompressionBudget budget,
      final Supplier<@Nullable ThreadGroup> threadGroupSupplier,
      final int maxThreads,
      final String threadNamePrefix,
      final Duration keepAlive) {
    this.budget = Objects.requireNonNull(budget, "budget");
    this.threadGroupSupplier = Objects.requireNonNull(threadGroupSupplier, "threadGroupSupplier");
    this.threadNamePrefix = Objects.requireNonNull(threadNamePrefix, "threadNamePrefix");
    if (maxThreads <= 0) {
      throw new IllegalArgumentException("Expected maxThreads > 0, got " + maxThreads);
    }
    executor =
        new ThreadPoolExecutor(
            maxThreads,
            maxThreads,
            keepAlive.toNanos(),
            TimeUnit.NANOSECONDS,
            new LinkedBlockingQueue<>(),
            this::newWorker);
    executor.allowCoreThreadTimeOut(true);
  }

  /**
   * @param budget broker-wide budget shared by every compressor
   * @param threadGroupSupplier queried each time a worker thread is created; returns the group for
   *     the new worker, or {@code null} to inherit the group of the thread that creates it
   * @param maxThreads maximum number of worker threads of this compressor
   * @param threadNamePrefix prefix for worker thread names
   */
  public static BackupCompressor create(
      final BackupCompressionBudget budget,
      final Supplier<@Nullable ThreadGroup> threadGroupSupplier,
      final int maxThreads,
      final String threadNamePrefix) {
    return create(budget, threadGroupSupplier, maxThreads, threadNamePrefix, DEFAULT_KEEP_ALIVE);
  }

  static BackupCompressor create(
      final BackupCompressionBudget budget,
      final Supplier<@Nullable ThreadGroup> threadGroupSupplier,
      final int maxThreads,
      final String threadNamePrefix,
      final Duration keepAlive) {
    return new BackupCompressor(
        budget, threadGroupSupplier, maxThreads, threadNamePrefix, keepAlive);
  }

  /**
   * Reserves space for one raw frame at a time on the calling thread. The operation may call {@link
   * #compress} for that frame but must not retain the buffers or perform network I/O.
   */
  public <T extends @Nullable Object> T withRawFrameBuffer(final IOOperation<T> operation)
      throws IOException {
    return withRawFrameBuffers(1, operation);
  }

  /**
   * Like {@link #withRawFrameBuffer}, but reserves space for {@code count} raw frames at once. Use
   * this instead of nesting calls, which can deadlock.
   */
  public <T extends @Nullable Object> T withRawFrameBuffers(
      final int count, final IOOperation<T> operation) throws IOException {
    if (count < 1 || count > 2L * budget.maxConcurrency()) {
      throw new IllegalArgumentException("Invalid raw frame reservation: " + count);
    }
    final var permits = budget.rawFramePermits();
    acquirePermits(permits, count);
    try {
      return operation.run();
    } finally {
      permits.release(count);
    }
  }

  /**
   * Takes a budget permit on the calling thread, then runs the operation on a worker thread and
   * blocks until it finishes. Exceptions thrown by the operation are rethrown as is.
   *
   * @throws InterruptedIOException if the calling thread is interrupted; the interrupt flag stays
   *     set and the operation is either never started or has already exited
   * @throws IOException if the operation fails or the compressor is closed
   */
  public <T extends @Nullable Object> T compress(final IOOperation<T> operation)
      throws IOException {
    acquirePermits(budget.compressionPermits(), 1);
    final var task = new Task<>(operation);
    try {
      executor.execute(task);
    } catch (final RejectedExecutionException e) {
      task.cancel();
      throw closedException();
    }

    try {
      task.finished.await();
    } catch (final InterruptedException e) {
      if (task.cancel()) {
        executor.remove(task);
      } else {
        task.interruptRunner();
        awaitUninterruptibly(task.finished);
      }
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while waiting for backup compression");
    }
    return task.outcome();
  }

  /**
   * Rejects new operations, wakes callers waiting for a budget permit, cancels queued operations
   * and interrupts running ones, then waits until every worker has exited, even if the calling
   * thread is interrupted; its interrupt flag is restored afterwards. Every pending {@link
   * #compress} call returns or throws.
   */
  @Override
  public void close() {
    synchronized (budgetWaiters) {
      closed = true;
      budgetWaiters.forEach(Thread::interrupt);
    }
    for (final var queued : executor.shutdownNow()) {
      if (queued instanceof final Task<?> task) {
        task.cancel();
      }
    }
    awaitWorkersExited();
  }

  private void acquirePermits(final Semaphore permits, final int count) throws IOException {
    final var current = Thread.currentThread();
    synchronized (budgetWaiters) {
      if (closed) {
        throw closedException();
      }
      budgetWaiters.add(current);
    }
    try {
      permits.acquire(count);
    } catch (final InterruptedException e) {
      if (closed) {
        throw closedException();
      }
      current.interrupt();
      throw new InterruptedIOException("Interrupted while waiting for backup compression budget");
    } finally {
      synchronized (budgetWaiters) {
        budgetWaiters.remove(current);
      }
    }
    if (closed) {
      // close() may have interrupted us after the permit was granted; that interrupt was ours
      Thread.interrupted();
      permits.release(count);
      throw closedException();
    }
  }

  private void awaitWorkersExited() {
    boolean interrupted = false;
    try {
      while (true) {
        try {
          if (executor.awaitTermination(CLOSE_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS)) {
            return;
          }
          LOG.warn("Backup compression did not stop within {}, still waiting", CLOSE_TIMEOUT);
        } catch (final InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private Thread newWorker(final Runnable worker) {
    var thread =
        Thread.ofPlatform().daemon().name(threadNamePrefix + createdThreads.getAndIncrement());
    final var threadGroup = threadGroupSupplier.get();
    if (threadGroup != null) {
      thread = thread.group(threadGroup);
    }
    return thread.unstarted(worker);
  }

  int liveThreadCount() {
    return executor.getPoolSize();
  }

  int queuedTaskCount() {
    return executor.getQueue().size();
  }

  private static IOException closedException() {
    return new IOException("BackupCompressor is closed");
  }

  private static void awaitUninterruptibly(final CountDownLatch latch) {
    while (true) {
      try {
        latch.await();
        return;
      } catch (final InterruptedException ignored) {
        // the caller restores the interrupt flag once the worker has exited
      }
    }
  }

  @FunctionalInterface
  public interface IOOperation<T extends @Nullable Object> {
    T run() throws IOException;
  }

  private enum State {
    PENDING,
    RUNNING,
    DONE,
    CANCELLED
  }

  private final class Task<T extends @Nullable Object> implements Runnable {
    private final IOOperation<T> operation;
    private final CountDownLatch finished = new CountDownLatch(1);
    // guarded by this; runner is only set while RUNNING so an interrupt never hits a later task
    private State state = State.PENDING;
    private @Nullable Thread runner;

    @SuppressWarnings("NullAway.Init") // only read after the operation returned it
    private T result;

    private @Nullable Throwable failure;

    private Task(final IOOperation<T> operation) {
      this.operation = operation;
    }

    @Override
    public void run() {
      synchronized (this) {
        if (state != State.PENDING) {
          return;
        }
        state = State.RUNNING;
        runner = Thread.currentThread();
      }
      try {
        final T value = operation.run();
        synchronized (this) {
          result = value;
        }
      } catch (final Throwable t) {
        synchronized (this) {
          failure = t;
        }
      } finally {
        synchronized (this) {
          runner = null;
          state = State.DONE;
        }
        budget.compressionPermits().release();
        // drop an interrupt aimed at this task before the worker picks up the next one
        Thread.interrupted();
        finished.countDown();
      }
    }

    private synchronized boolean cancel() {
      if (state != State.PENDING) {
        return false;
      }
      state = State.CANCELLED;
      budget.compressionPermits().release();
      finished.countDown();
      return true;
    }

    private synchronized void interruptRunner() {
      if (runner != null) {
        runner.interrupt();
      }
    }

    private synchronized T outcome() throws IOException {
      if (state == State.CANCELLED) {
        throw closedException();
      }
      switch (failure) {
        case null -> {
          return result;
        }
        case final IOException e -> throw e;
        case final RuntimeException e -> throw e;
        case final Error e -> throw e;
        default -> throw new IOException("Backup compression failed", failure);
      }
    }
  }
}
