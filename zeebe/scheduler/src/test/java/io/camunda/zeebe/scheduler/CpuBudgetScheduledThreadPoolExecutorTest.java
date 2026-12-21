/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

final class CpuBudgetScheduledThreadPoolExecutorTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private final ThreadGroup group = new ThreadGroup("tenant");
  private final ActorScheduler scheduler =
      ActorScheduler.newActorScheduler()
          .setActorThreadFactory(new DefaultActorThreadFactory("tenant-", group))
          .setCpuBoundActorThreadCount(1)
          .setIoBoundActorThreadCount(1)
          .build();
  private final CpuBudgetGate gate = scheduler.cpuBudgetGate();
  private final AtomicReference<Thread> worker = new AtomicReference<>();
  private final CpuBudgetScheduledThreadPoolExecutor executor =
      new CpuBudgetScheduledThreadPoolExecutor(
          group,
          gate,
          1,
          runnable -> {
            final var thread = new Thread(group, runnable, "background");
            worker.set(thread);
            return thread;
          },
          new ScheduledThreadPoolExecutor.AbortPolicy());

  @AfterEach
  void shutDownExecutor() throws InterruptedException {
    executor.shutdownNow();
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void shouldWaitForRefillWithoutBlockingTheTenantActors() throws Exception {
    scheduler.start();
    try {
      gate.setExhausted(true);
      final var background = executor.submit(() -> Thread.currentThread().getThreadGroup());
      awaitBudgetWait();
      assertThat(background.isDone()).isFalse();

      final var actorStarted = new CompletableFuture<Thread>();
      scheduler.submitActor(
          new Actor() {
            @Override
            protected boolean pausesWhenCpuBudgetExhausted() {
              return false;
            }

            @Override
            protected void onActorStarted() {
              actorStarted.complete(Thread.currentThread());
            }
          },
          SchedulingHints.ioBound());
      final var actorThread = actorStarted.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      assertThat(actorThread.getThreadGroup()).isSameAs(group);
      assertThat(actorThread).isNotSameAs(worker.get());
      assertThat(background.isDone()).isFalse();

      gate.setExhausted(false);
      assertThat(background.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isSameAs(group);
    } finally {
      scheduler.close();
    }
  }

  @Test
  void shouldReleaseWaitingTaskWhenGateRetires() throws Exception {
    gate.setExhausted(true);
    final var task = executor.submit(() -> 42);
    awaitBudgetWait();
    gate.retire();
    assertThat(task.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(42);
  }

  @Test
  void shouldCancelBudgetDeferredWorkOnExporterShutdownWithoutOpeningTheTenantGate()
      throws Exception {
    // given
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    gate.setExhausted(true);
    final var task = executor.submit(() -> 42);
    awaitBudgetWait();

    // when
    executor.shutdown();

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(task.isCancelled()).isTrue();
    assertThat(gate.isExhausted()).isTrue();
  }

  @Test
  void shouldDiscardDeferredTaskWhenBudgetRefillsDuringShutdown() throws Exception {
    // given
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    gate.setExhausted(true);
    final var task = executor.submit(() -> 42);
    awaitBudgetWait();

    // when - keep the worker from rechecking the shutdown policy until the gate is open
    synchronized (gate) {
      executor.shutdown();
      gate.setExhausted(false);
    }

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(task.isCancelled()).isTrue();
  }

  @Test
  void shouldWakeAndCancelDeferredTaskWhenDiscardPolicyIsSetAfterShutdown() throws Exception {
    // given - let the worker enter the budget wait only after the shutdown notification
    gate.setExhausted(true);
    final Future<Integer> task;
    synchronized (gate) {
      task = executor.submit(() -> 42);
      executor.shutdown();
    }
    awaitBudgetWait();

    // when
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(task.isCancelled()).isTrue();
    assertThat(gate.isExhausted()).isTrue();
  }

  @Test
  void shouldCancelDeferredPeriodicTaskWhenPeriodicPolicyIsDisabledOnShutdown() throws Exception {
    // given
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(true);
    executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    gate.setExhausted(true);
    final var task = executor.scheduleAtFixedRate(() -> {}, 0, 1, TimeUnit.DAYS);
    awaitBudgetWait();

    // when
    executor.shutdown();

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(task.isCancelled()).isTrue();
    assertThat(gate.isExhausted()).isTrue();
  }

  @Test
  void shouldWakeAndCancelDeferredPeriodicTaskWhenPeriodicPolicyIsSetAfterShutdown()
      throws Exception {
    // given
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(true);
    executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
    gate.setExhausted(true);
    final Future<?> task;
    synchronized (gate) {
      task = executor.scheduleAtFixedRate(() -> {}, 0, 1, TimeUnit.DAYS);
      executor.shutdown();
    }
    awaitBudgetWait();

    // when
    executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(task.isCancelled()).isTrue();
    assertThat(gate.isExhausted()).isTrue();
  }

  @Test
  void shouldHonorBudgetWhileDrainingAnOrdinaryExecutor() throws Exception {
    // given
    gate.setExhausted(true);
    final var task = executor.submit(() -> 42);
    awaitBudgetWait();

    // when
    executor.shutdown();

    // then
    assertThat(task.isDone()).isFalse();
    gate.setExhausted(false);
    assertThat(task.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isEqualTo(42);
  }

  @Test
  void shouldTerminateAfterCancellingBudgetDeferredTaskWithDefaultPolicies() throws Exception {
    // given
    gate.setExhausted(true);
    final var task = executor.submit(() -> 42);
    awaitBudgetWait();

    // when
    task.cancel(true);
    executor.shutdown();

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(gate.isExhausted()).isTrue();
  }

  @Test
  void shouldReleaseWorkerWhenDeferredTaskIsCancelledAfterShutdown() throws Exception {
    // given - the worker starts waiting after the shutdown notification
    gate.setExhausted(true);
    final Future<?> task;
    synchronized (gate) {
      task = executor.submit(() -> {});
      executor.shutdown();
    }
    awaitBudgetWait();

    // when
    task.cancel(false);

    // then
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(gate.isExhausted()).isTrue();
  }

  @Test
  void shouldCancelWaitingTaskOnImmediateShutdown() throws Exception {
    gate.setExhausted(true);
    final var task = executor.submit(() -> 42);
    awaitBudgetWait();
    executor.shutdownNow();
    assertThat(executor.awaitTermination(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertThat(task.isCancelled()).isTrue();
  }

  @Test
  void shouldNotInvokeOriginalThreadRunWhenMovingWorkerToTenantGroup() {
    // given
    final var originalRunCalled = new AtomicBoolean();
    executor.setThreadFactory(
        task ->
            new Thread(task) {
              @Override
              public void run() {
                originalRunCalled.set(true);
                super.run();
              }
            });

    // when
    final var workerGroup = executor.submit(() -> Thread.currentThread().getThreadGroup());

    // then
    assertThat(workerGroup).succeedsWithin(TIMEOUT).isSameAs(group);
    assertThat(originalRunCalled).isFalse();
  }

  @Test
  void shouldKeepWorkerInTenantGroupWhenReplacingFactory() throws Exception {
    final Thread.UncaughtExceptionHandler handler = (thread, error) -> {};
    executor.setThreadFactory(
        Thread.ofPlatform()
            .name("custom-worker")
            .daemon(true)
            .uncaughtExceptionHandler(handler)
            .factory());
    executor
        .submit(
            () -> {
              final var current = Thread.currentThread();
              assertThat(current.getThreadGroup()).isSameAs(group);
              assertThat(current.getName()).isEqualTo("custom-worker");
              assertThat(current.isDaemon()).isTrue();
              assertThat(current.getUncaughtExceptionHandler()).isSameAs(handler);
            })
        .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
  }

  private void awaitBudgetWait() {
    await()
        .atMost(TIMEOUT)
        .until(
            () ->
                worker.get() != null
                    && worker.get().getState() == Thread.State.TIMED_WAITING
                    && Arrays.stream(worker.get().getStackTrace())
                        .anyMatch(
                            frame ->
                                frame.getMethodName().equals("awaitOpen")
                                    && frame.getClassName().equals(CpuBudgetGate.class.getName())));
  }
}
