/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.common.BackupWorkerPool.Priority;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class BackupWorkerPoolTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  @ParameterizedTest
  @CsvSource({"1,4", "2,4", "3,6", "4,8", "8,8", "32,8"})
  void shouldComputeDefaultMaxThreadsClampedForSmallAndLargePods(
      final int cpus, final int expected) {
    assertThat(BackupWorkerPool.defaultMaxThreads(cpus)).isEqualTo(expected);
  }

  @Test
  void shouldValidateConstructorArguments() {
    assertThatThrownBy(() -> BackupWorkerPool.defaultMaxThreads(0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new BackupWorkerPool(" ", 4, Duration.ofSeconds(1), () -> null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new BackupWorkerPool("backup-", 0, Duration.ofSeconds(1), () -> null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new BackupWorkerPool("backup-", 4, Duration.ZERO, () -> null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new BackupWorkerPool("backup-", 4, Duration.ofMillis(-1), () -> null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldStartWithZeroWorkersAndSpawnPlatformThreadsInSuppliedThreadGroup() throws Exception {
    final var group = new ThreadGroup("physical-tenant-test");
    try (final var pool =
        new BackupWorkerPool("tenant-backup-", 4, Duration.ofSeconds(10), () -> group)) {
      assertThat(pool.liveWorkerCount()).isZero();

      final var observedGroup = new CompletableFuture<ThreadGroup>();
      final var isVirtual = new CompletableFuture<Boolean>();
      final var threadName = new CompletableFuture<String>();
      pool.execute(
          () -> {
            final var current = Thread.currentThread();
            observedGroup.complete(current.getThreadGroup());
            isVirtual.complete(current.isVirtual());
            threadName.complete(current.getName());
          });

      assertThat(observedGroup.get(5, TimeUnit.SECONDS)).isSameAs(group);
      assertThat(isVirtual.get(5, TimeUnit.SECONDS)).isFalse();
      assertThat(threadName.get(5, TimeUnit.SECONDS)).startsWith("tenant-backup-");
      assertThat(pool.liveWorkerCount()).isEqualTo(1);
    }
  }

  @Test
  void shouldReuseSingleHotThreadAndShrinkBurstThreadsViaLifo() throws Exception {
    try (final var pool = new BackupWorkerPool("lifo-", 4, Duration.ofMillis(120), () -> null)) {
      // Trigger a 3-way overlapping burst so 3 platform threads are created.
      final var started = new CountDownLatch(3);
      final var release = new CountDownLatch(1);
      final var burstThreadIds = ConcurrentHashMap.<Long>newKeySet();
      for (int i = 0; i < 3; i++) {
        pool.execute(
            () -> {
              burstThreadIds.add(Thread.currentThread().threadId());
              started.countDown();
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
      }
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(pool.liveWorkerCount()).isEqualTo(3);
      release.countDown();

      // Wait until all 3 workers become idle, then tick periodically faster than keepAlive.
      awaitCondition(() -> pool.idleWorkerCount() == 3, TIMEOUT);

      final Set<Long> steadyThreadIds = ConcurrentHashMap.newKeySet();
      final long end = System.nanoTime() + Duration.ofMillis(450).toNanos();
      while (System.nanoTime() < end) {
        final var done = new CompletableFuture<Long>();
        pool.execute(() -> done.complete(Thread.currentThread().threadId()));
        steadyThreadIds.add(done.get(5, TimeUnit.SECONDS));
        Thread.sleep(35);
      }

      // LIFO reuse keeps exactly 1 hot thread alive while the 2 colder burst threads expire.
      assertThat(steadyThreadIds).hasSize(1);
      assertThat(burstThreadIds).containsAll(steadyThreadIds);
      assertThat(pool.liveWorkerCount()).isEqualTo(1);

      // Going completely idle shrinks all the way down to 0 threads.
      awaitCondition(() -> pool.liveWorkerCount() == 0, TIMEOUT);
    }
  }

  @Test
  void shouldCapWorkersAtMaxThreadsAndQueueOverflowWithoutBlockingCaller() throws Exception {
    try (final var pool = new BackupWorkerPool("capped-", 2, Duration.ofSeconds(5), () -> null)) {
      final var started = new CountDownLatch(2);
      final var release = new CountDownLatch(1);
      final var completed = new AtomicInteger();
      final var maxObservedConcurrent = new AtomicInteger();
      final var currentConcurrent = new AtomicInteger();

      for (int i = 0; i < 6; i++) {
        // execute() must return immediately even when all 2 workers are blocked.
        pool.execute(
            () -> {
              final int active = currentConcurrent.incrementAndGet();
              maxObservedConcurrent.accumulateAndGet(active, Math::max);
              started.countDown();
              try {
                release.await(5, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                currentConcurrent.decrementAndGet();
                completed.incrementAndGet();
              }
            });
      }

      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(pool.liveWorkerCount()).isEqualTo(2);
      assertThat(pool.queuedTaskCount()).isEqualTo(4);

      release.countDown();
      awaitCondition(() -> completed.get() == 6, TIMEOUT);
      assertThat(maxObservedConcurrent.get()).isEqualTo(2);
    }
  }

  @Test
  void shouldSurviveTaskRuntimeExceptionAndClearLeftoverInterruptFlag() throws Exception {
    try (final var pool =
        new BackupWorkerPool("resilient-", 1, Duration.ofSeconds(5), () -> null)) {
      final var failed = new CountDownLatch(1);
      pool.execute(
          () -> {
            Thread.currentThread().interrupt();
            failed.countDown();
            throw new IllegalStateException("boom");
          });
      assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();

      final var interruptedInNextTask = new CompletableFuture<Boolean>();
      pool.execute(() -> interruptedInNextTask.complete(Thread.currentThread().isInterrupted()));
      assertThat(interruptedInNextTask.get(5, TimeUnit.SECONDS)).isFalse();
    }
  }

  @Test
  void shouldDrainPendingTasksOnOrderlyShutdownAndRejectNewSubmissions() throws Exception {
    final var pool = new BackupWorkerPool("drain-", 1, Duration.ofSeconds(5), () -> null);
    final var started = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var ran = new ArrayList<Integer>();

    pool.execute(
        () -> {
          started.countDown();
          try {
            release.await(5, TimeUnit.SECONDS);
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          synchronized (ran) {
            ran.add(1);
          }
        });
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

    pool.execute(
        () -> {
          synchronized (ran) {
            ran.add(2);
          }
        });
    pool.shutdown();

    assertThat(pool.isShutdown()).isTrue();
    assertThatThrownBy(() -> pool.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);

    release.countDown();
    assertThat(pool.awaitTermination(TIMEOUT)).isTrue();
    assertThat(pool.isTerminated()).isTrue();
    assertThat(ran).containsExactly(1, 2);
  }

  @Test
  void shouldInterruptActiveWorkersAndReturnQueuedTasksOnShutdownNow() throws Exception {
    final var pool = new BackupWorkerPool("force-", 1, Duration.ofSeconds(5), () -> null);
    final var started = new CountDownLatch(1);
    final var interrupted = new AtomicReference<Boolean>(false);

    pool.execute(
        () -> {
          started.countDown();
          try {
            Thread.sleep(Duration.ofSeconds(30));
          } catch (final InterruptedException e) {
            interrupted.set(true);
            Thread.currentThread().interrupt();
          }
        });
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

    final Runnable queuedTask = () -> {};
    pool.execute(queuedTask);

    final var dropped = pool.shutdownNow();
    assertThat(dropped).containsExactly(queuedTask);
    assertThat(pool.awaitTermination(TIMEOUT)).isTrue();
    assertThat(interrupted.get()).isTrue();
  }

  @Test
  void shouldCompleteCloseAsyncImmediatelyWhenIdleAndEscalateOnStuckWorker() throws Exception {
    final var idlePool = new BackupWorkerPool("idle-close-", 2, Duration.ofSeconds(5), () -> null);
    assertThat(idlePool.closeAsync()).isCompleted();
    assertThat(idlePool.isTerminated()).isTrue();

    final var busyPool = new BackupWorkerPool("busy-close-", 1, Duration.ofSeconds(5), () -> null);
    final var started = new CountDownLatch(1);
    final var interrupted = new AtomicReference<Boolean>(false);
    busyPool.execute(
        () -> {
          started.countDown();
          try {
            Thread.sleep(Duration.ofSeconds(30));
          } catch (final InterruptedException e) {
            interrupted.set(true);
            Thread.currentThread().interrupt();
          }
        });
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

    final var closed = busyPool.closeAsync(Duration.ofMillis(80));
    assertThat(closed).succeedsWithin(TIMEOUT);
    assertThat(busyPool.isTerminated()).isTrue();
    assertThat(interrupted.get()).isTrue();
  }

  @Test
  void shouldDrainHighBeforeNormalBeforeLowAndPreserveFifoWithinPriority() throws Exception {
    try (final var pool = new BackupWorkerPool("priority-", 1, Duration.ofSeconds(5), () -> null)) {
      final var started = new CountDownLatch(1);
      final var release = new CountDownLatch(1);
      final List<String> order = Collections.synchronizedList(new ArrayList<>());

      pool.execute(
          () -> {
            started.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

      final var lowExecutor = pool.executor(Priority.LOW);
      final var normalExecutor = pool.executor(Priority.NORMAL);
      final var highExecutor = pool.executor(Priority.HIGH);

      lowExecutor.execute(() -> order.add("low-1"));
      lowExecutor.execute(() -> order.add("low-2"));
      normalExecutor.execute(() -> order.add("normal-1"));
      pool.execute(() -> order.add("normal-2"));
      highExecutor.execute(() -> order.add("high-1"));
      highExecutor.execute(() -> order.add("high-2"));

      assertThat(pool.queuedTaskCount()).isEqualTo(6);
      assertThat(pool.queuedTaskCount(Priority.HIGH)).isEqualTo(2);
      assertThat(pool.queuedTaskCount(Priority.NORMAL)).isEqualTo(2);
      assertThat(pool.queuedTaskCount(Priority.LOW)).isEqualTo(2);

      release.countDown();
      awaitCondition(() -> order.size() == 6, TIMEOUT);

      assertThat(order)
          .containsExactly("high-1", "high-2", "normal-1", "normal-2", "low-1", "low-2");
      assertThat(pool.queuedTaskCount()).isZero();
    }
  }

  @Test
  void shouldReturnDroppedTasksInPriorityOrderOnShutdownNow() throws Exception {
    final var pool = new BackupWorkerPool("drop-order-", 1, Duration.ofSeconds(5), () -> null);
    final var started = new CountDownLatch(1);
    pool.execute(
        () -> {
          started.countDown();
          try {
            Thread.sleep(Duration.ofSeconds(30));
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

    final Runnable lowTask = () -> {};
    final Runnable normalTask = () -> {};
    final Runnable highTask = () -> {};
    pool.execute(Priority.LOW, lowTask);
    pool.execute(Priority.NORMAL, normalTask);
    pool.execute(Priority.HIGH, highTask);

    final var dropped = pool.shutdownNow();
    assertThat(dropped).containsExactly(highTask, normalTask, lowTask);
    assertThat(pool.queuedTaskCount()).isZero();
    assertThat(pool.awaitTermination(TIMEOUT)).isTrue();
  }

  private static void awaitCondition(
      final java.util.function.BooleanSupplier condition, final Duration timeout)
      throws InterruptedException {
    final long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(10);
    }
    assertThat(condition.getAsBoolean()).isTrue();
  }
}
