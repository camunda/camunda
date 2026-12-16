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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class BoundedVirtualThreadExecutorTest {

  @Test
  void shouldRunAtMostMaxConcurrentTasksAndQueueTheRest() throws Exception {
    // given
    final var release = new CountDownLatch(1);
    final var active = new AtomicInteger();
    final var peak = new AtomicInteger();
    final var completed = new CountDownLatch(6);
    final var twoStarted = new CountDownLatch(2);
    final var threeStarted = new CountDownLatch(3);
    final var allVirtual = new AtomicBoolean(true);
    final List<Runnable> tasks = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      tasks.add(
          () -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            twoStarted.countDown();
            threeStarted.countDown();
            allVirtual.compareAndSet(true, Thread.currentThread().isVirtual());
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            } finally {
              active.decrementAndGet();
              completed.countDown();
            }
          });
    }

    try (final var executor = new BoundedVirtualThreadExecutor("test-bounded-", 2)) {
      // when - a burst of six blocking tasks is submitted
      tasks.forEach(executor::execute);

      // then - only two run while the rest wait without a thread
      assertThat(twoStarted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(threeStarted.await(200, TimeUnit.MILLISECONDS)).isFalse();

      // when
      release.countDown();

      // then - queued tasks run as earlier ones finish, never above the limit
      assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(peak).hasValue(2);
      assertThat(allVirtual).isTrue();
    } finally {
      release.countDown();
    }
  }

  @Test
  void shouldCancelQueuedTasksAndRejectNewOnesOnClose() throws Exception {
    // given - one running task occupies the only slot and a second task is queued
    final var started = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var queuedRan = new AtomicBoolean(false);
    final var executor = new BoundedVirtualThreadExecutor("test-bounded-close-", 1);
    final var running =
        new FutureTask<Void>(
            () -> {
              started.countDown();
              release.await(5, TimeUnit.SECONDS);
              return null;
            });
    final var queued = new FutureTask<Void>(() -> queuedRan.set(true), null);
    try {
      executor.execute(running);
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      executor.execute(queued);

      // when
      executor.close();

      // then - the queued task is cancelled without running, new tasks are rejected, and the
      // running task is left to finish on its own
      assertThat(queued.isCancelled()).isTrue();
      assertThatThrownBy(() -> executor.execute(() -> {}))
          .isInstanceOf(RejectedExecutionException.class);
      assertThat(running.isDone()).isFalse();

      release.countDown();
      running.get(5, TimeUnit.SECONDS);
      assertThat(queuedRan).isFalse();
    } finally {
      release.countDown();
      executor.close();
    }
  }

  @Test
  void shouldNotRetainRemovedQueuedTasks() throws Exception {
    // given - the only slot is blocked
    final var started = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var removedRan = new AtomicBoolean(false);
    try (final var executor = new BoundedVirtualThreadExecutor("test-bounded-remove-", 1)) {
      executor.execute(
          () -> {
            started.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

      // when - repeated tasks queue behind it and are removed again
      for (int i = 0; i < 50; i++) {
        final Runnable task = () -> removedRan.set(true);
        executor.execute(task);
        assertThat(executor.remove(task)).isTrue();
      }

      // then - none is retained, and none runs once the slot frees up
      assertThat(executor.queuedTaskCount()).isZero();
      release.countDown();
      final var drained = new CountDownLatch(1);
      executor.execute(drained::countDown);
      assertThat(drained.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(removedRan).isFalse();
    } finally {
      release.countDown();
    }
  }

  @Test
  void shouldNotCarryInterruptIntoNextQueuedTask() throws Exception {
    // given - the first task leaves its thread interrupted and a second task is queued behind it
    final var firstStarted = new CountDownLatch(1);
    final var releaseFirst = new CountDownLatch(1);
    final var secondSawInterrupt = new AtomicBoolean(true);
    final var secondDone = new CountDownLatch(1);
    try (final var executor = new BoundedVirtualThreadExecutor("test-bounded-interrupt-", 1)) {
      executor.execute(
          () -> {
            firstStarted.countDown();
            try {
              releaseFirst.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            Thread.currentThread().interrupt();
          });
      assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
      executor.execute(
          () -> {
            secondSawInterrupt.set(Thread.currentThread().isInterrupted());
            secondDone.countDown();
          });

      // when
      releaseFirst.countDown();

      // then
      assertThat(secondDone.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(secondSawInterrupt).isFalse();
    } finally {
      releaseFirst.countDown();
    }
  }
}
