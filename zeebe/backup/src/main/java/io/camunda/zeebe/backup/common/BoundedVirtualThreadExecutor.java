/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import org.jspecify.annotations.Nullable;

/**
 * Runs blocking backup tasks on virtual threads, at most {@code maxConcurrent} at a time.
 *
 * <p>Tasks beyond the limit wait in FIFO order as plain queued objects: they hold no thread, no
 * store permit, and no snapshot reservation until a running task finishes and its virtual thread
 * picks up the next queued task. A burst of submissions therefore never starts more than {@code
 * maxConcurrent} blocking workers.
 *
 * <p>{@link #close()} rejects new tasks and cancels queued tasks that are {@link Future}s (so their
 * completion hooks run) without starting them. It neither interrupts nor waits for running tasks;
 * their owners cancel and await them. Owners cancelling a queued task {@link #remove(Runnable)} it,
 * so cancelled tasks never pile up behind blocked workers.
 *
 * <p>Use this executor for blocking {@code ObjectStore} network I/O and backup orchestration: a
 * virtual thread unmounts from its carrier while it waits on I/O. Do not use it for CPU-intensive
 * native {@code zstd-jni} compression, which would pin carriers; use {@code BackupCompressor}
 * ({@code #72446}) instead. It runs on platform threads in the physical tenant's {@link
 * ThreadGroup}, gated by the broker-wide {@code BackupCompressionBudget}, so CPU is attributed per
 * tenant.
 */
public final class BoundedVirtualThreadExecutor implements Executor, AutoCloseable {

  private final int maxConcurrent;
  private final ExecutorService threads;
  private final Object lock = new Object();
  private final ArrayDeque<Runnable> queued = new ArrayDeque<>();
  private int running;
  private boolean closed;

  public BoundedVirtualThreadExecutor(final String threadNamePrefix, final int maxConcurrent) {
    Objects.requireNonNull(threadNamePrefix, "threadNamePrefix");
    if (maxConcurrent <= 0) {
      throw new IllegalArgumentException("Expected maxConcurrent > 0, got " + maxConcurrent);
    }
    this.maxConcurrent = maxConcurrent;
    threads =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(threadNamePrefix, 0).factory());
  }

  @Override
  public void execute(final Runnable task) {
    Objects.requireNonNull(task, "task");
    synchronized (lock) {
      if (closed) {
        throw new RejectedExecutionException("Executor is closed");
      }
      if (running >= maxConcurrent) {
        queued.add(task);
        return;
      }
      running++;
    }
    try {
      threads.execute(() -> runThenDrainQueue(task));
    } catch (final RejectedExecutionException e) {
      synchronized (lock) {
        running--;
      }
      throw e;
    }
  }

  /**
   * Removes {@code task} if it still waits for a free slot, so it never runs and is no longer
   * retained.
   *
   * @return whether {@code task} was queued
   */
  public boolean remove(final Runnable task) {
    synchronized (lock) {
      return queued.remove(task);
    }
  }

  /** The number of tasks waiting for a free slot. */
  public int queuedTaskCount() {
    synchronized (lock) {
      return queued.size();
    }
  }

  @Override
  public void close() {
    final List<Runnable> discarded;
    synchronized (lock) {
      closed = true;
      discarded = new ArrayList<>(queued);
      queued.clear();
    }
    discarded.forEach(BoundedVirtualThreadExecutor::cancelIfFuture);
    threads.shutdown();
  }

  private void runThenDrainQueue(final Runnable first) {
    @Nullable Runnable task = first;
    while (task != null) {
      try {
        task.run();
      } catch (final RuntimeException | Error e) {
        Thread.currentThread()
            .getUncaughtExceptionHandler()
            .uncaughtException(Thread.currentThread(), e);
      }
      // Never carry one task's interrupt into the next task run on this thread.
      Thread.interrupted();
      task = nextOrRelease();
    }
  }

  private @Nullable Runnable nextOrRelease() {
    synchronized (lock) {
      final Runnable next = closed ? null : queued.poll();
      if (next == null) {
        running--;
      }
      return next;
    }
  }

  private static void cancelIfFuture(final Runnable task) {
    if (task instanceof final Future<?> future) {
      future.cancel(false);
    }
  }
}
