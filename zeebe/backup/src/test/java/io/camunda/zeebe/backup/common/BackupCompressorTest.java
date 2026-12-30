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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressor.IOOperation;
import io.camunda.zeebe.backup.log.BackupLogRollup;
import io.camunda.zeebe.backup.log.TestBackupLog;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupCompressorTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final List<BackupCompressor> compressors = new ArrayList<>();
  private final CountDownLatch release = new CountDownLatch(1);

  @AfterEach
  void tearDown() {
    release.countDown();
    compressors.forEach(BackupCompressor::close);
  }

  @ParameterizedTest
  @CsvSource({"1,1", "3,1", "7,1", "8,2", "11,2", "12,3", "16,4"})
  void shouldDeriveDefaultConcurrencyFromAvailableProcessors(final int cpus, final int expected) {
    // when
    final int concurrency = BackupCompressionBudget.defaultConcurrency(cpus);

    // then
    assertThat(concurrency).isEqualTo(expected);
  }

  @Test
  void shouldAllowTwoRawFramesPerCompressionPermit() {
    // when
    final var budget = BackupCompressionBudget.withConcurrency(2);

    // then
    assertThat(budget.rawFramePermits().availablePermits()).isEqualTo(4);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void shouldRejectNonPositiveConcurrency(final int value) {
    // when / then
    assertThatThrownBy(() -> BackupCompressionBudget.withConcurrency(value))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> BackupCompressionBudget.defaultConcurrency(value))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> compressor(BackupCompressionBudget.withConcurrency(1), null, value))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldReserveOneRawSlotPerRollupDecoder(final boolean overlap, @TempDir final Path scratch)
      throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var store = new InMemoryObjectStore();
    final var history = UUID.randomUUID();
    final var log = TestBackupLog.entries(1, 1, 4, 1);
    TestBackupLog.put(store, history, log.subList(0, 2));
    TestBackupLog.put(store, history, log.subList(overlap ? 1 : 2, 4));
    final var rollup = new BackupLogRollup(store, compressor(budget, null, 1), scratch);

    // when - hold the worker permit so the rollup has reserved its raw memory but can't finish
    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      budget.compressionPermits().acquire();
      final var result =
          executor.submit(
              () -> rollup.rollUp(TestBackupLog.LOG_ID, new Stretch(history, 0, 4), Instant.MAX));
      try {
        awaitCondition(() -> budget.queuedWorkers() == 1);
        // then
        assertThat(budget.rawFramePermits().availablePermits()).isEqualTo(overlap ? 0 : 1);
      } finally {
        budget.compressionPermits().release();
      }
      assertThat(result.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isOne();
      assertThat(budget.rawFramePermits().availablePermits()).isEqualTo(2);
    }
  }

  @Test
  void shouldReturnRawFrameBuffersWhenClosedRightAfterReservingThem() {
    // given - a compressor that is closed as soon as all buffers are reserved
    final var budget = spy(BackupCompressionBudget.withConcurrency(2));
    final var compressor = compressor(budget, null, 1);
    final var reserved = new AtomicInteger();
    final var buffers =
        new Semaphore(4) {
          @Override
          public void acquire(final int permits) throws InterruptedException {
            super.acquire(permits);
            reserved.set(permits);
            compressor.close();
          }
        };
    doReturn(buffers).when(budget).rawFramePermits();
    final var started = new AtomicBoolean();

    // when / then
    assertThatThrownBy(
            () ->
                compressor.withRawFrameBuffers(
                    4,
                    () -> {
                      started.set(true);
                      return null;
                    }))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("closed");
    assertThat(reserved).hasValue(4);
    assertThat(started).isFalse();
    assertThat(buffers.availablePermits()).isEqualTo(4);
  }

  @Test
  void shouldStartWorkersLazilyAndShrinkToZeroWhenIdle() throws IOException {
    // given
    final var compressor =
        compressor(BackupCompressionBudget.withConcurrency(1), null, 1, Duration.ofMillis(50));
    assertThat(compressor.liveThreadCount()).isZero();

    // when
    final int threadsWhileRunning = compressor.compress(compressor::liveThreadCount);

    // then
    assertThat(threadsWhileRunning).isOne();
    awaitCondition(() -> compressor.liveThreadCount() == 0);
  }

  @Test
  void shouldLookUpThreadGroupWhenCreatingEachWorker() throws IOException {
    // given
    final var group = new AtomicReference<@Nullable ThreadGroup>();
    final var compressor =
        BackupCompressor.create(
            BackupCompressionBudget.withConcurrency(1),
            group::get,
            1,
            "compressor-test-",
            Duration.ofMillis(50));
    compressors.add(compressor);
    final var tenantGroup = new ThreadGroup("physical-tenant-late");
    group.set(tenantGroup);

    // when
    final var firstWorkerGroup = compressor.compress(() -> Thread.currentThread().getThreadGroup());
    awaitCondition(() -> compressor.liveThreadCount() == 0);
    group.set(null);
    final var secondWorkerGroup =
        compressor.compress(() -> Thread.currentThread().getThreadGroup());

    // then
    assertThat(firstWorkerGroup).isSameAs(tenantGroup);
    assertThat(secondWorkerGroup).isSameAs(Thread.currentThread().getThreadGroup());
  }

  @Test
  void shouldRunWorkersInThreadGroupWithNamePrefix() throws IOException {
    // given
    final var group = new ThreadGroup("physical-tenant-a");
    final var compressor = compressor(BackupCompressionBudget.withConcurrency(1), group, 1);

    // when
    final var worker = compressor.compress(Thread::currentThread);

    // then
    assertThat(worker.getThreadGroup()).isSameAs(group);
    assertThat(worker.getName()).startsWith("compressor-test-");
    assertThat(worker.isVirtual()).isFalse();
    assertThat(worker.isDaemon()).isTrue();
  }

  @Test
  void shouldReturnNullResult() throws IOException {
    // given
    final var compressor = compressor(BackupCompressionBudget.withConcurrency(1), null, 1);

    // when
    final @Nullable String result = compressor.compress(() -> null);

    // then
    assertThat(result).isNull();
  }

  @Test
  void shouldRethrowOperationFailuresAndReleasePermit() {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var compressor = compressor(budget, null, 1);
    final var ioFailure = new IOException("disk full");
    final var uncheckedFailure = new IllegalStateException("corrupt frame");

    // when / then
    assertThatThrownBy(() -> compressor.compress(fail(ioFailure))).isSameAs(ioFailure);
    assertThatThrownBy(() -> compressor.compress(fail(uncheckedFailure)))
        .isSameAs(uncheckedFailure);
    assertThat(budget.availablePermits()).isOne();
  }

  @Test
  void shouldRethrowErrorAndReleasePermit() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var compressor = compressor(budget, null, 1);
    final var error = new AssertionError("broken invariant");

    // when / then
    assertThatThrownBy(
            () ->
                compressor.compress(
                    () -> {
                      throw error;
                    }))
        .isSameAs(error);
    assertThat(budget.availablePermits()).isOne();
    assertThat(call(compressor, () -> "next").get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
        .isEqualTo("next");
  }

  @Test
  void shouldCapConcurrentOperationsAcrossCompressorsByBudget() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(2);
    final var active = new AtomicInteger();
    final var maxActive = new AtomicInteger();
    final var bothActive = new CountDownLatch(2);
    final IOOperation<Void> operation =
        () -> {
          maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
          bothActive.countDown();
          awaitRelease();
          active.decrementAndGet();
          return null;
        };
    final List<CompletableFuture<Void>> calls = new ArrayList<>();

    // when
    for (int i = 0; i < 3; i++) {
      final var compressor = compressor(budget, new ThreadGroup("tenant-" + i), 2);
      calls.add(call(compressor, operation));
      calls.add(call(compressor, operation));
    }
    assertThat(bothActive.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    awaitCondition(() -> budget.queuedWorkers() == 4);
    release.countDown();

    // then
    CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new))
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(maxActive).hasValue(2);
    assertThat(budget.availablePermits()).isEqualTo(2);
  }

  @Test
  void shouldGrantPermitsInArrivalOrderAcrossCompressors() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final var holder = call(compressor(budget, null, 1), this::awaitRelease);
    awaitCondition(() -> budget.availablePermits() == 0);
    final List<CompletableFuture<Boolean>> waiters = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      final var label = "tenant-" + i;
      waiters.add(call(compressor(budget, null, 1), () -> order.add(label)));
      final int queued = i + 1;
      awaitCondition(() -> budget.queuedWorkers() == queued);
    }

    // when
    release.countDown();

    // then
    holder.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    CompletableFuture.allOf(waiters.toArray(CompletableFuture[]::new))
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(order).containsExactly("tenant-0", "tenant-1", "tenant-2");
  }

  @Test
  void shouldThrowOnInterruptOnlyAfterRunningOperationExited() throws Exception {
    // given
    final var compressor = compressor(BackupCompressionBudget.withConcurrency(1), null, 1);
    final var started = new CountDownLatch(1);
    final var operationExited = new AtomicBoolean();
    final var exitedWhenCallerReturned = new AtomicBoolean();
    final var callerInterruptFlag = new AtomicBoolean();
    final var callerFailure = new CompletableFuture<Throwable>();
    final IOOperation<Void> stallingOperation =
        () -> {
          started.countDown();
          try {
            awaitRelease();
          } finally {
            // keep touching the inputs for a while after the interrupt
            parkUninterruptibly(Duration.ofMillis(100));
            operationExited.set(true);
          }
          return null;
        };
    final var caller =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    compressor.compress(stallingOperation);
                    callerFailure.complete(null);
                  } catch (final Throwable t) {
                    exitedWhenCallerReturned.set(operationExited.get());
                    callerInterruptFlag.set(Thread.currentThread().isInterrupted());
                    callerFailure.complete(t);
                  }
                });
    assertThat(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();

    // when
    caller.interrupt();

    // then
    assertThat(callerFailure.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
        .isInstanceOf(InterruptedIOException.class);
    assertThat(exitedWhenCallerReturned).isTrue();
    assertThat(callerInterruptFlag).isTrue();
  }

  @Test
  void shouldNeverStartQueuedOperationWhenCallerInterrupted() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(2);
    final var compressor = compressor(budget, null, 1);
    final var holder = call(compressor, this::awaitRelease);
    awaitCondition(() -> budget.availablePermits() == 1);
    final var queuedRan = new AtomicBoolean();
    final var queued = new CallerThread(compressor, () -> queuedRan.getAndSet(true));
    awaitCondition(() -> compressor.queuedTaskCount() == 1);

    // when
    queued.thread.interrupt();

    // then
    assertThat(queued.failure()).isInstanceOf(InterruptedIOException.class);
    assertThat(queued.interruptFlag).isTrue();
    assertThat(compressor.queuedTaskCount()).isZero();
    assertThat(budget.availablePermits()).isOne();
    release.countDown();
    holder.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(compressor.compress(() -> "next")).isEqualTo("next");
    assertThat(queuedRan).isFalse();
    assertThat(budget.availablePermits()).isEqualTo(2);
  }

  @Test
  void shouldWaitForBudgetWithoutWorkerThreadAndFailPromptlyOnClose() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var holder = call(compressor(budget, null, 1), this::awaitRelease);
    awaitCondition(() -> budget.availablePermits() == 0);
    final var waitingCompressor = compressor(budget, null, 4);
    final var waiterRan = new AtomicBoolean();
    final var waiter = call(waitingCompressor, () -> waiterRan.getAndSet(true));
    awaitCondition(() -> budget.queuedWorkers() == 1);
    assertThat(waitingCompressor.liveThreadCount()).isZero();

    // when
    waitingCompressor.close();

    // then
    assertThat(failureOf(waiter)).isInstanceOf(IOException.class).hasMessageContaining("closed");
    assertThat(budget.queuedWorkers()).isZero();
    assertThat(budget.availablePermits()).isZero();
    release.countDown();
    holder.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(waiterRan).isFalse();
    assertThat(budget.availablePermits()).isOne();
  }

  @Test
  void shouldStopWaitingForPermitWhenCallerInterrupted() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var holder = call(compressor(budget, null, 1), this::awaitRelease);
    awaitCondition(() -> budget.availablePermits() == 0);
    final var waiterRan = new AtomicBoolean();
    final var waiter =
        new CallerThread(compressor(budget, null, 1), () -> waiterRan.getAndSet(true));
    awaitCondition(() -> budget.queuedWorkers() == 1);

    // when
    waiter.thread.interrupt();

    // then
    assertThat(waiter.failure()).isInstanceOf(InterruptedIOException.class);
    assertThat(waiter.interruptFlag).isTrue();
    assertThat(budget.queuedWorkers()).isZero();
    release.countDown();
    holder.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    assertThat(waiterRan).isFalse();
    assertThat(budget.availablePermits()).isOne();
  }

  @Test
  void shouldSettleRunningQueuedAndPermitWaitingOperationsOnClose() throws Exception {
    // given
    final var budget = BackupCompressionBudget.withConcurrency(2);
    final var compressor = compressor(budget, null, 1);
    final var running = call(compressor, this::awaitRelease);
    awaitCondition(() -> budget.availablePermits() == 1);
    final var queued = call(compressor, () -> "never");
    awaitCondition(() -> compressor.queuedTaskCount() == 1);
    final var otherCompressor = compressor(budget, null, 1);
    final var waitingForPermit = call(otherCompressor, () -> "never");
    awaitCondition(() -> budget.queuedWorkers() == 1);

    // when
    otherCompressor.close();
    compressor.close();

    // then
    assertThat(failureOf(running)).isInstanceOf(InterruptedIOException.class);
    assertThat(failureOf(queued)).isInstanceOf(IOException.class).hasMessageContaining("closed");
    assertThat(failureOf(waitingForPermit))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("closed");
    assertThat(budget.availablePermits()).isEqualTo(2);
    assertThatThrownBy(() -> compressor.compress(() -> "late"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void shouldReturnFromCloseOnlyAfterRunningOperationExitedEvenWhenInterrupted() throws Exception {
    // given
    final var compressor = compressor(BackupCompressionBudget.withConcurrency(1), null, 1);
    final var started = new CountDownLatch(1);
    final var operationExited = new AtomicBoolean();
    final var running =
        call(
            compressor,
            () -> {
              started.countDown();
              try {
                awaitRelease();
              } finally {
                // ignore the shutdown interrupt for a while before exiting
                parkUninterruptibly(Duration.ofMillis(100));
                operationExited.set(true);
              }
              return null;
            });
    assertThat(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    final var exitedWhenCloseReturned = new CompletableFuture<Boolean>();
    final var closerInterruptFlag = new AtomicBoolean();

    // when
    Thread.ofVirtual()
        .start(
            () -> {
              Thread.currentThread().interrupt();
              compressor.close();
              closerInterruptFlag.set(Thread.currentThread().isInterrupted());
              exitedWhenCloseReturned.complete(operationExited.get());
            });

    // then
    assertThat(exitedWhenCloseReturned.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(closerInterruptFlag).isTrue();
    assertThat(failureOf(running)).isInstanceOf(InterruptedIOException.class);
  }

  private BackupCompressor compressor(
      final BackupCompressionBudget budget,
      final @Nullable ThreadGroup group,
      final int maxThreads) {
    return compressor(budget, group, maxThreads, BackupCompressor.DEFAULT_KEEP_ALIVE);
  }

  private BackupCompressor compressor(
      final BackupCompressionBudget budget,
      final @Nullable ThreadGroup group,
      final int maxThreads,
      final Duration keepAlive) {
    final var compressor =
        BackupCompressor.create(budget, () -> group, maxThreads, "compressor-test-", keepAlive);
    compressors.add(compressor);
    return compressor;
  }

  private @Nullable Void awaitRelease() throws InterruptedIOException {
    try {
      release.await();
      return null;
    } catch (final InterruptedException e) {
      throw new InterruptedIOException("interrupted");
    }
  }

  private static <T extends @Nullable Object> CompletableFuture<T> call(
      final BackupCompressor compressor, final IOOperation<T> operation) {
    final var result = new CompletableFuture<T>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                result.complete(compressor.compress(operation));
              } catch (final Throwable t) {
                result.completeExceptionally(t);
              }
            });
    return result;
  }

  private static Throwable failureOf(final CompletableFuture<?> call) {
    return call.handle((ignored, failure) -> failure)
        .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS)
        .join();
  }

  private static <T> IOOperation<T> fail(final IOException failure) {
    return () -> {
      throw failure;
    };
  }

  private static <T> IOOperation<T> fail(final RuntimeException failure) {
    return () -> {
      throw failure;
    };
  }

  private static void parkUninterruptibly(final Duration duration) {
    final long deadline = System.nanoTime() + duration.toNanos();
    for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
      LockSupport.parkNanos(left);
    }
  }

  private static void awaitCondition(final BooleanSupplier condition) {
    final long deadline = System.nanoTime() + TIMEOUT.toNanos();
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).describedAs("condition met in time").isLessThan(deadline);
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
  }

  /** Calls {@code compress} on a virtual thread and records how it ended. */
  private static final class CallerThread {
    private final CompletableFuture<Throwable> failure = new CompletableFuture<>();
    private final AtomicBoolean interruptFlag = new AtomicBoolean();
    private final Thread thread;

    private CallerThread(final BackupCompressor compressor, final IOOperation<?> operation) {
      thread =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      compressor.compress(operation);
                      failure.complete(null);
                    } catch (final Throwable t) {
                      interruptFlag.set(Thread.currentThread().isInterrupted());
                      failure.complete(t);
                    }
                  });
    }

    private Throwable failure() throws Exception {
      return failure.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }
  }
}
