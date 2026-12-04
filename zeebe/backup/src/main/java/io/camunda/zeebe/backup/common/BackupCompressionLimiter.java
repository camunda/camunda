/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Broker-wide, priority-aware concurrency limiter for CPU-intensive backup compression.
 *
 * <p>Decouples compression concurrency from both thread counts and object-store network connection
 * pools so that parallel uploads across partitions or physical tenants cannot spike container CPU
 * and trigger Linux CFS throttling on 2–3 vCPU pods.
 *
 * <p>Waiting callers are served strictly in FIFO order within each {@link Priority} lane, with
 * {@link Priority#HIGH} callers (urgent log uploads that unblock local journal compaction) always
 * admitted ahead of queued {@link Priority#LOW} callers (deferrable maintenance rollups).
 */
public final class BackupCompressionLimiter {

  private final int maxPermits;
  private final ReentrantLock lock = new ReentrantLock();
  private final Deque<Waiter> highWaiters = new ArrayDeque<>();
  private final Deque<Waiter> lowWaiters = new ArrayDeque<>();
  private int available;

  public BackupCompressionLimiter(final int maxPermits) {
    if (maxPermits <= 0) {
      throw new IllegalArgumentException("Expected maxPermits > 0, got " + maxPermits);
    }
    this.maxPermits = maxPermits;
    available = maxPermits;
  }

  /**
   * Creates a limiter sized for the JVM's available processors via {@link
   * #defaultConcurrency(int)}.
   */
  public static BackupCompressionLimiter forAvailableProcessors() {
    return new BackupCompressionLimiter(
        defaultConcurrency(Runtime.getRuntime().availableProcessors()));
  }

  /**
   * Computes the default broker-wide compression concurrency for the given CPU count: {@code max(1,
   * cpus / 4)} — 1 on 2–7 vCPU pods, 2 on 8–11 vCPU, 4 on 16 vCPU.
   */
  public static int defaultConcurrency(final int availableProcessors) {
    if (availableProcessors <= 0) {
      throw new IllegalArgumentException(
          "Expected availableProcessors > 0, got " + availableProcessors);
    }
    return Math.max(1, availableProcessors / 4);
  }

  /**
   * Acquires a compression permit, blocking until one is available or the calling thread is
   * interrupted.
   */
  public Permit acquire(final Priority priority) throws InterruptedException {
    Objects.requireNonNull(priority, "priority");
    lock.lockInterruptibly();
    try {
      if (canAcquireImmediatelyLocked(priority)) {
        available--;
        return new PermitImpl();
      }
      final var queue = queueFor(priority);
      final var waiter = new Waiter();
      queue.addLast(waiter);
      try {
        while (!waiter.acquired) {
          waiter.granted.await();
        }
        return new PermitImpl();
      } catch (final InterruptedException e) {
        if (waiter.acquired) {
          // A releaser already transferred a permit to us concurrently with the interrupt.
          releasePermitLocked();
        } else {
          queue.removeFirstOccurrence(waiter);
        }
        throw e;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Acquires a permit immediately without blocking, respecting any queued higher-priority waiters.
   */
  public Optional<Permit> tryAcquire(final Priority priority) {
    Objects.requireNonNull(priority, "priority");
    lock.lock();
    try {
      if (!canAcquireImmediatelyLocked(priority)) {
        return Optional.empty();
      }
      available--;
      return Optional.of(new PermitImpl());
    } finally {
      lock.unlock();
    }
  }

  public int maxPermits() {
    return maxPermits;
  }

  public int availablePermits() {
    lock.lock();
    try {
      return available;
    } finally {
      lock.unlock();
    }
  }

  public int queuedWaiters(final Priority priority) {
    Objects.requireNonNull(priority, "priority");
    lock.lock();
    try {
      return queueFor(priority).size();
    } finally {
      lock.unlock();
    }
  }

  private boolean canAcquireImmediatelyLocked(final Priority priority) {
    if (available <= 0) {
      return false;
    }
    return switch (priority) {
      case HIGH -> highWaiters.isEmpty();
      case LOW -> highWaiters.isEmpty() && lowWaiters.isEmpty();
    };
  }

  private Deque<Waiter> queueFor(final Priority priority) {
    return switch (priority) {
      case HIGH -> highWaiters;
      case LOW -> lowWaiters;
    };
  }

  private void releasePermit() {
    lock.lock();
    try {
      releasePermitLocked();
    } finally {
      lock.unlock();
    }
  }

  private void releasePermitLocked() {
    final var next = !highWaiters.isEmpty() ? highWaiters.pollFirst() : lowWaiters.pollFirst();
    if (next != null) {
      next.acquired = true;
      next.granted.signal();
    } else {
      available++;
    }
  }

  public enum Priority {
    /** Urgent log uploads whose completion unblocks local journal compaction. */
    HIGH,
    /** Deferrable background maintenance such as L0-to-L1 rollups. */
    LOW
  }

  /** An acquired compression permit; {@link #close()} is idempotent. */
  public interface Permit extends AutoCloseable {
    @Override
    void close();
  }

  private final class PermitImpl implements Permit {
    private final AtomicBoolean released = new AtomicBoolean(false);

    @Override
    public void close() {
      if (released.compareAndSet(false, true)) {
        releasePermit();
      }
    }
  }

  private final class Waiter {
    final Condition granted = lock.newCondition();
    boolean acquired;
  }
}
