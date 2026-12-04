/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lazy, LIFO-shrinking platform-thread pool for blocking backup work (compression and object-store
 * I/O).
 *
 * <p>Unlike {@link java.util.concurrent.ThreadPoolExecutor} with an unbounded queue (which either
 * refuses to scale past core threads or wakes idle core threads FIFO so periodic ticks keep every
 * thread alive), this pool hands new tasks to the most recently used idle worker first (LIFO). A
 * periodic non-overlapping workload therefore reuses a single hot thread, idle pools shrink down to
 * zero threads, and temporary bursts caused by tail-latency stalls scale up to {@code maxThreads}
 * and expire cleanly once the burst subsides.
 *
 * <p>When all {@code maxThreads} workers are busy, queued tasks are drained by {@link Priority}
 * ({@link Priority#HIGH} before {@link Priority#NORMAL} before {@link Priority#LOW}), preserving
 * FIFO order within each priority lane so latency-sensitive log uploads and queries do not wait
 * behind queued snapshot uploads or maintenance rollups. Callers can obtain a plain {@link
 * Executor} view bound to a priority via {@link #executor(Priority)}.
 *
 * <p>Worker threads are created as daemon platform threads inside the supplied {@link ThreadGroup}
 * (when provided), allowing per-tenant CPU samplers to attribute blocking and native compression
 * CPU without pinning the JVM's virtual-thread carrier pool. {@link #execute(Runnable)} never
 * blocks on I/O or waits for a free worker slot, so it is safe to call from Zeebe actor threads.
 */
public final class BackupWorkerPool implements Executor, AutoCloseable {

  /**
   * Default idle timeout, kept well above typical CPU-sampler intervals (100 ms) so short bursts
   * are attributed accurately before idle workers exit.
   */
  public static final Duration DEFAULT_KEEP_ALIVE = Duration.ofSeconds(60);

  private static final Logger LOG = LoggerFactory.getLogger(BackupWorkerPool.class);
  private static final Duration DEFAULT_CLOSE_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration FORCE_CLOSE_WAIT = Duration.ofSeconds(2);

  private final String threadNamePrefix;
  private final int maxThreads;
  private final long keepAliveNanos;
  private final Supplier<@Nullable ThreadGroup> threadGroupSupplier;
  private final AtomicInteger threadSequence = new AtomicInteger();

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition terminated = lock.newCondition();
  private final CompletableFuture<Void> terminationFuture = new CompletableFuture<>();
  private final Deque<IdleSlot> idleWorkers = new ArrayDeque<>();
  private final Map<Priority, Deque<Runnable>> pendingTasks = new EnumMap<>(Priority.class);
  private final Set<Thread> liveThreads = new HashSet<>();

  private int pendingTaskCount;
  private int workerCount;
  private boolean shutdown;
  private boolean shutdownNow;
  private boolean forceShutdownScheduled;

  /**
   * Creates a pool with the given name prefix, thread ceiling, idle timeout, and optional {@link
   * ThreadGroup} supplier.
   *
   * @param threadNamePrefix prefix for created worker thread names (e.g. {@code "backup-worker-"})
   * @param maxThreads maximum concurrent platform threads ({@code >= 1})
   * @param keepAlive idle timeout after which unused workers exit (must be positive)
   * @param threadGroupSupplier supplies the {@link ThreadGroup} for newly spawned threads, or
   *     {@code null} to inherit the caller's thread group
   */
  public BackupWorkerPool(
      final String threadNamePrefix,
      final int maxThreads,
      final Duration keepAlive,
      final Supplier<@Nullable ThreadGroup> threadGroupSupplier) {
    Objects.requireNonNull(threadNamePrefix, "threadNamePrefix");
    if (threadNamePrefix.isBlank()) {
      throw new IllegalArgumentException("Expected non-blank threadNamePrefix");
    }
    if (maxThreads <= 0) {
      throw new IllegalArgumentException("Expected maxThreads > 0, got " + maxThreads);
    }
    Objects.requireNonNull(keepAlive, "keepAlive");
    if (keepAlive.isNegative() || keepAlive.isZero()) {
      throw new IllegalArgumentException("Expected positive keepAlive, got " + keepAlive);
    }
    this.threadNamePrefix = threadNamePrefix;
    this.maxThreads = maxThreads;
    keepAliveNanos = keepAlive.toNanos();
    this.threadGroupSupplier = Objects.requireNonNull(threadGroupSupplier, "threadGroupSupplier");
    for (final var priority : Priority.values()) {
      pendingTasks.put(priority, new ArrayDeque<>());
    }
  }

  /** Creates a pool sized for the JVM's available processors using {@link #DEFAULT_KEEP_ALIVE}. */
  public static BackupWorkerPool create(
      final String threadNamePrefix, final Supplier<@Nullable ThreadGroup> threadGroupSupplier) {
    return new BackupWorkerPool(
        threadNamePrefix,
        defaultMaxThreads(Runtime.getRuntime().availableProcessors()),
        DEFAULT_KEEP_ALIVE,
        threadGroupSupplier);
  }

  /**
   * Computes the default thread ceiling for the given CPU count: {@code clamp(cpus * 2, 4, 8)} — 4
   * on 2 vCPU, 6 on 3 vCPU, and 8 on 4+ vCPU pods. LIFO reuse keeps steady-state thread count at
   * 0–1 while still absorbing overlapping I/O stalls.
   */
  public static int defaultMaxThreads(final int availableProcessors) {
    if (availableProcessors <= 0) {
      throw new IllegalArgumentException(
          "Expected availableProcessors > 0, got " + availableProcessors);
    }
    return Math.clamp((long) availableProcessors * 2, 4, 8);
  }

  /** Executes {@code command} at {@link Priority#NORMAL}. */
  @Override
  public void execute(final Runnable command) {
    execute(Priority.NORMAL, command);
  }

  /**
   * Executes {@code command} at the given {@code priority}. Never blocks on I/O or waits for a free
   * worker slot, so it is safe to call from Zeebe actor threads.
   */
  public void execute(final Priority priority, final Runnable command) {
    Objects.requireNonNull(priority, "priority");
    Objects.requireNonNull(command, "command");
    lock.lock();
    try {
      if (shutdown) {
        throw new RejectedExecutionException(
            "BackupWorkerPool '" + threadNamePrefix + "' is shut down");
      }
      final var slot = idleWorkers.pollFirst();
      if (slot != null) {
        slot.active = false;
        slot.assignedTask = command;
        slot.wakeUp.signal();
        return;
      }
      if (workerCount < maxThreads) {
        startWorkerLocked(command);
        return;
      }
      enqueuePendingLocked(priority, command);
    } finally {
      lock.unlock();
    }
  }

  /** Returns a plain {@link Executor} view that submits every task at {@code priority}. */
  public Executor executor(final Priority priority) {
    Objects.requireNonNull(priority, "priority");
    return command -> execute(priority, command);
  }

  /** Initiates an orderly shutdown: previously submitted tasks run, new tasks are rejected. */
  public void shutdown() {
    final boolean completedNow;
    lock.lock();
    try {
      if (shutdown) {
        return;
      }
      shutdown = true;
      wakeAllIdleWorkersLocked();
      completedNow = isTerminatedLocked();
      if (completedNow) {
        terminated.signalAll();
      }
    } finally {
      lock.unlock();
    }
    if (completedNow) {
      terminationFuture.complete(null);
    }
  }

  /**
   * Cancels queued tasks that have not started and interrupts all live worker threads.
   *
   * @return tasks that were waiting in the queue and will not run
   */
  public List<Runnable> shutdownNow() {
    final List<Runnable> dropped;
    final boolean completedNow;
    lock.lock();
    try {
      shutdown = true;
      shutdownNow = true;
      dropped = drainPendingLocked();
      wakeAllIdleWorkersLocked();
      for (final var thread : liveThreads) {
        thread.interrupt();
      }
      completedNow = isTerminatedLocked();
      if (completedNow) {
        terminated.signalAll();
      }
    } finally {
      lock.unlock();
    }
    if (completedNow) {
      terminationFuture.complete(null);
    }
    return dropped;
  }

  /**
   * Non-blocking shutdown suitable for actor teardown: stops accepting new tasks, lets in-flight
   * work finish up to {@code gracefulTimeout}, and escalates to {@link #shutdownNow()} if workers
   * are still running when the timeout elapses.
   */
  public CompletableFuture<Void> closeAsync(final Duration gracefulTimeout) {
    Objects.requireNonNull(gracefulTimeout, "gracefulTimeout");
    final boolean completedNow;
    final boolean scheduleEscalation;
    lock.lock();
    try {
      shutdown = true;
      wakeAllIdleWorkersLocked();
      completedNow = isTerminatedLocked();
      if (completedNow) {
        terminated.signalAll();
        scheduleEscalation = false;
      } else if (!forceShutdownScheduled) {
        forceShutdownScheduled = true;
        scheduleEscalation = true;
      } else {
        scheduleEscalation = false;
      }
    } finally {
      lock.unlock();
    }
    if (completedNow) {
      terminationFuture.complete(null);
      return terminationFuture;
    }
    if (scheduleEscalation) {
      final long delayNanos = Math.max(0L, gracefulTimeout.toNanos());
      CompletableFuture.delayedExecutor(delayNanos, TimeUnit.NANOSECONDS)
          .execute(
              () -> {
                if (!isTerminated()) {
                  shutdownNow();
                }
              });
    }
    return terminationFuture;
  }

  /** Non-blocking shutdown with the default 10-second graceful drain timeout. */
  public CompletableFuture<Void> closeAsync() {
    return closeAsync(DEFAULT_CLOSE_TIMEOUT);
  }

  /**
   * Waits until all worker threads have exited after shutdown, or until {@code timeout} elapses.
   */
  public boolean awaitTermination(final Duration timeout) throws InterruptedException {
    Objects.requireNonNull(timeout, "timeout");
    long remainingNanos = Math.max(0L, timeout.toNanos());
    lock.lock();
    try {
      while (!isTerminatedLocked()) {
        if (remainingNanos <= 0L) {
          return false;
        }
        remainingNanos = terminated.awaitNanos(remainingNanos);
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  /** Returns {@code true} once {@link #shutdown()} or {@link #shutdownNow()} has been invoked. */
  public boolean isShutdown() {
    lock.lock();
    try {
      return shutdown;
    } finally {
      lock.unlock();
    }
  }

  /** Returns {@code true} once shut down and all worker threads have exited. */
  public boolean isTerminated() {
    lock.lock();
    try {
      return isTerminatedLocked();
    } finally {
      lock.unlock();
    }
  }

  public int maxThreads() {
    return maxThreads;
  }

  public int liveWorkerCount() {
    lock.lock();
    try {
      return workerCount;
    } finally {
      lock.unlock();
    }
  }

  public int idleWorkerCount() {
    lock.lock();
    try {
      return idleWorkers.size();
    } finally {
      lock.unlock();
    }
  }

  public int queuedTaskCount() {
    lock.lock();
    try {
      return pendingTaskCount;
    } finally {
      lock.unlock();
    }
  }

  public int queuedTaskCount(final Priority priority) {
    Objects.requireNonNull(priority, "priority");
    lock.lock();
    try {
      return Objects.requireNonNull(pendingTasks.get(priority)).size();
    } finally {
      lock.unlock();
    }
  }

  @Override
  public void close() {
    shutdown();
    boolean interrupted = false;
    try {
      if (!awaitTermination(DEFAULT_CLOSE_TIMEOUT)) {
        shutdownNow();
        awaitTermination(FORCE_CLOSE_WAIT);
      }
    } catch (final InterruptedException e) {
      interrupted = true;
      shutdownNow();
      try {
        awaitTermination(FORCE_CLOSE_WAIT);
      } catch (final InterruptedException ignored) {
        // already recording interrupt below
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private void startWorkerLocked(final Runnable firstTask) {
    final var group = threadGroupSupplier.get();
    final var name = threadNamePrefix + threadSequence.getAndIncrement();
    final var thread = new Thread(group, () -> runWorker(firstTask), name);
    thread.setDaemon(true);
    workerCount++;
    liveThreads.add(thread);
    try {
      thread.start();
    } catch (final Throwable t) {
      liveThreads.remove(thread);
      workerCount--;
      if (isTerminatedLocked()) {
        terminated.signalAll();
      }
      throw t;
    }
  }

  private void runWorker(final Runnable firstTask) {
    @Nullable Runnable task = firstTask;
    try {
      while (task != null) {
        runTask(task);
        task = nextTask();
      }
    } finally {
      onWorkerExit();
    }
  }

  private void runTask(final Runnable task) {
    try {
      task.run();
    } catch (final RuntimeException e) {
      LOG.error("Uncaught exception in backup worker '{}'", Thread.currentThread().getName(), e);
    }
  }

  private @Nullable Runnable nextTask() {
    lock.lock();
    try {
      while (true) {
        if (shutdownNow) {
          return null;
        }
        // Clear any leftover interrupt from the previous task while the pool is still open.
        if (!shutdown) {
          Thread.interrupted();
        }
        final var queued = pollPendingLocked();
        if (queued != null) {
          return queued.task();
        }
        if (shutdown) {
          return null;
        }
        final var slot = new IdleSlot();
        idleWorkers.addFirst(slot);
        long remainingNanos = keepAliveNanos;
        try {
          while (slot.active && !shutdown && remainingNanos > 0L) {
            remainingNanos = slot.wakeUp.awaitNanos(remainingNanos);
          }
        } catch (final InterruptedException e) {
          if (shutdownNow) {
            removeSlotLocked(slot);
            return null;
          }
          // Spurious or external interrupt while idle; loop to re-check state.
          if (slot.active) {
            removeSlotLocked(slot);
            continue;
          }
        }
        if (!slot.active) {
          return Objects.requireNonNull(slot.assignedTask);
        }
        removeSlotLocked(slot);
        if (!shutdownNow) {
          final var lateQueued = pollPendingLocked();
          if (lateQueued != null) {
            return lateQueued.task();
          }
        }
        return null;
      }
    } finally {
      lock.unlock();
    }
  }

  private void onWorkerExit() {
    final boolean completedNow;
    lock.lock();
    try {
      liveThreads.remove(Thread.currentThread());
      workerCount--;
      if (!shutdownNow && pendingTaskCount > 0 && workerCount < maxThreads) {
        final var replacement = pollPendingLocked();
        if (replacement != null) {
          try {
            startWorkerLocked(replacement.task());
          } catch (final Throwable t) {
            requeueFrontLocked(replacement);
            LOG.error("Failed to spawn replacement backup worker for '{}'", threadNamePrefix, t);
          }
        }
      }
      completedNow = isTerminatedLocked();
      if (completedNow) {
        terminated.signalAll();
      }
    } finally {
      lock.unlock();
    }
    if (completedNow) {
      terminationFuture.complete(null);
    }
  }

  private void enqueuePendingLocked(final Priority priority, final Runnable task) {
    Objects.requireNonNull(pendingTasks.get(priority)).addLast(task);
    pendingTaskCount++;
  }

  private void requeueFrontLocked(final QueuedTask queuedTask) {
    Objects.requireNonNull(pendingTasks.get(queuedTask.priority())).addFirst(queuedTask.task());
    pendingTaskCount++;
  }

  private @Nullable QueuedTask pollPendingLocked() {
    if (pendingTaskCount == 0) {
      return null;
    }
    for (final var priority : Priority.values()) {
      final var queue = Objects.requireNonNull(pendingTasks.get(priority));
      final var task = queue.pollFirst();
      if (task != null) {
        pendingTaskCount--;
        return new QueuedTask(priority, task);
      }
    }
    return null;
  }

  private List<Runnable> drainPendingLocked() {
    if (pendingTaskCount == 0) {
      return List.of();
    }
    final var dropped = new ArrayList<Runnable>(pendingTaskCount);
    for (final var priority : Priority.values()) {
      final var queue = Objects.requireNonNull(pendingTasks.get(priority));
      dropped.addAll(queue);
      queue.clear();
    }
    pendingTaskCount = 0;
    return List.copyOf(dropped);
  }

  private void removeSlotLocked(final IdleSlot slot) {
    if (slot.active) {
      idleWorkers.removeFirstOccurrence(slot);
      slot.active = false;
    }
  }

  private void wakeAllIdleWorkersLocked() {
    for (final var slot : idleWorkers) {
      slot.wakeUp.signal();
    }
  }

  private boolean isTerminatedLocked() {
    return shutdown && workerCount == 0;
  }

  /** Queue drainage priority when all worker threads are busy (highest to lowest). */
  public enum Priority {
    /** Latency-sensitive log uploads (unblocking journal compaction) and control/query calls. */
    HIGH,
    /** Background snapshot uploads and general backup work. */
    NORMAL,
    /** Deferrable background maintenance such as L0-to-L1 rollups and retention sweeps. */
    LOW
  }

  private record QueuedTask(Priority priority, Runnable task) {}

  private final class IdleSlot {
    final Condition wakeUp = lock.newCondition();
    @Nullable Runnable assignedTask;
    boolean active = true;
  }
}
