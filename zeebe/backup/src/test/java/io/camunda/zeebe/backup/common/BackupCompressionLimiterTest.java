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

import io.camunda.zeebe.backup.common.BackupCompressionLimiter.Priority;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class BackupCompressionLimiterTest {

  @ParameterizedTest
  @CsvSource({"1,1", "2,1", "3,1", "4,1", "6,1", "7,1", "8,2", "11,2", "12,3", "16,4"})
  void shouldDeriveDefaultConcurrencyFromAvailableProcessors(final int cpus, final int expected) {
    assertThat(BackupCompressionLimiter.defaultConcurrency(cpus)).isEqualTo(expected);
  }

  @Test
  void shouldRejectNonPositiveArguments() {
    assertThatThrownBy(() -> new BackupCompressionLimiter(0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> BackupCompressionLimiter.defaultConcurrency(0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldMakePermitCloseIdempotent() throws Exception {
    final var limiter = new BackupCompressionLimiter(1);
    final var permit = limiter.acquire(Priority.HIGH);
    assertThat(limiter.availablePermits()).isZero();

    permit.close();
    permit.close();

    assertThat(limiter.availablePermits()).isEqualTo(1);
    assertThat(limiter.maxPermits()).isEqualTo(1);
  }

  @Test
  void shouldAdmitHighPriorityBeforeLowPriorityAndPreserveFifoWithinLane() throws Exception {
    final var limiter = new BackupCompressionLimiter(1);
    final var held = limiter.acquire(Priority.HIGH);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());

    final var low1 = startWaiter(limiter, Priority.LOW, "low-1", order);
    final var low2 = startWaiter(limiter, Priority.LOW, "low-2", order);
    awaitWaiters(limiter, Priority.LOW, 2);

    final var high1 = startWaiter(limiter, Priority.HIGH, "high-1", order);
    final var high2 = startWaiter(limiter, Priority.HIGH, "high-2", order);
    awaitWaiters(limiter, Priority.HIGH, 2);

    // tryAcquire(LOW) must not barge ahead of queued waiters.
    assertThat(limiter.tryAcquire(Priority.LOW)).isEmpty();

    held.close();
    low1.join(5_000);
    low2.join(5_000);
    high1.join(5_000);
    high2.join(5_000);

    assertThat(order).containsExactly("high-1", "high-2", "low-1", "low-2");
    assertThat(limiter.availablePermits()).isEqualTo(1);
  }

  @Test
  void shouldNotLeakPermitWhenWaiterIsInterrupted() throws Exception {
    final var limiter = new BackupCompressionLimiter(1);
    final var held = limiter.acquire(Priority.HIGH);
    final var caught = new AtomicReference<Throwable>();
    final var done = new CountDownLatch(1);

    final var thread =
        new Thread(
            () -> {
              try (final var ignored = limiter.acquire(Priority.LOW)) {
                // unreachable
              } catch (final InterruptedException e) {
                caught.set(e);
              } finally {
                done.countDown();
              }
            });
    thread.start();
    awaitWaiters(limiter, Priority.LOW, 1);

    thread.interrupt();
    assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(caught.get()).isInstanceOf(InterruptedException.class);
    assertThat(limiter.queuedWaiters(Priority.LOW)).isZero();

    held.close();
    assertThat(limiter.availablePermits()).isEqualTo(1);
    try (final var permit = limiter.tryAcquire(Priority.LOW).orElseThrow()) {
      assertThat(limiter.availablePermits()).isZero();
    }
    assertThat(limiter.availablePermits()).isEqualTo(1);
  }

  private static Thread startWaiter(
      final BackupCompressionLimiter limiter,
      final Priority priority,
      final String label,
      final List<String> order) {
    final var thread =
        new Thread(
            () -> {
              try (final var ignored = limiter.acquire(priority)) {
                order.add(label);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            "waiter-" + label);
    thread.start();
    return thread;
  }

  private static void awaitWaiters(
      final BackupCompressionLimiter limiter, final Priority priority, final int expected)
      throws InterruptedException {
    final long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (System.nanoTime() < deadline) {
      if (limiter.queuedWaiters(priority) == expected) {
        return;
      }
      Thread.sleep(5);
    }
    assertThat(limiter.queuedWaiters(priority)).isEqualTo(expected);
  }
}
