/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class CpuBudgetGateTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private final CpuBudgetGate gate = new CpuBudgetGate();
  private final RecordingActorThreadGroup cpuGroup = new RecordingActorThreadGroup("cpu");
  private final RecordingActorThreadGroup ioGroup = new RecordingActorThreadGroup("io");

  @Test
  void shouldNotSetAsidePausingTaskWhileOpen() {
    // given
    final var task = cpuGroup.scheduledTask(pausableActor());

    // when
    final var setAside = gate.trySetAside(task);

    // then
    assertThat(setAside).isFalse();
    assertThat(cpuGroup.submitted).isEmpty();
  }

  @Test
  void shouldNotSetAsideTaskOfActorThatKeepsRunningWhileExhausted() {
    // given an exhausted gate and an actor that opts out of pausing
    gate.setExhausted(true);
    final var task = cpuGroup.scheduledTask(new NonPausingActor("control"));

    // when
    final var setAside = gate.trySetAside(task);

    // then
    assertThat(setAside).isFalse();
    assertThat(cpuGroup.submitted).isEmpty();
  }

  @Test
  void shouldResubmitEverySetAsideTaskOnceAndWakeEachGroupOnce() {
    // given tasks of both thread groups set aside
    gate.setExhausted(true);
    final var firstCpuTask = cpuGroup.scheduledTask(pausableActor());
    final var secondCpuTask = cpuGroup.scheduledTask(pausableActor());
    final var ioTask = ioGroup.scheduledTask(pausableActor());
    assertThat(gate.trySetAside(firstCpuTask)).isTrue();
    assertThat(gate.trySetAside(secondCpuTask)).isTrue();
    assertThat(gate.trySetAside(ioTask)).isTrue();
    assertThat(cpuGroup.submitted).isEmpty();
    assertThat(ioGroup.submitted).isEmpty();

    // when
    gate.setExhausted(false);

    // then each task goes back to its own group, which is woken once to steal it
    assertThat(cpuGroup.submitted).containsExactly(firstCpuTask, secondCpuTask);
    assertThat(ioGroup.submitted).containsExactly(ioTask);
    assertThat(cpuGroup.wakeAlls).hasValue(1);
    assertThat(ioGroup.wakeAlls).hasValue(1);
  }

  @Test
  void shouldNotResubmitOrWakeAgainWhenAlreadyOpen() {
    // given a refill that released a set-aside task
    gate.setExhausted(true);
    final var task = cpuGroup.scheduledTask(pausableActor());
    assertThat(gate.trySetAside(task)).isTrue();
    gate.setExhausted(false);
    cpuGroup.submitted.clear();

    // when a late sample reports the debt as repaid again
    gate.setExhausted(false);

    // then nothing is released a second time
    assertThat(cpuGroup.submitted).isEmpty();
    assertThat(cpuGroup.wakeAlls).hasValue(1);
  }

  @Test
  void shouldOpenForGoodAndReleaseSetAsideTasksOnlyOnceWhenRetired() {
    // given a stopped scheduler whose actors are still set aside
    gate.setExhausted(true);
    final var task = cpuGroup.scheduledTask(pausableActor());
    assertThat(gate.trySetAside(task)).isTrue();

    // when the gate is retired, twice
    gate.retire();

    // then the scheduler can drain
    assertThat(gate.isExhausted()).isFalse();
    assertThat(cpuGroup.submitted).containsExactly(task);
    cpuGroup.submitted.clear();
    gate.retire();
    assertThat(cpuGroup.submitted).isEmpty();

    // and a sampler that still reports debt cannot close it again
    gate.setExhausted(true);
    assertThat(gate.isExhausted()).isFalse();
    assertThat(gate.trySetAside(cpuGroup.scheduledTask(pausableActor()))).isFalse();
  }

  /**
   * Covers the re-check under the lock: a worker that passed the lock-free exhaustion check must
   * not set a task aside once a refill has run, because {@link CpuBudgetGate} only resubmits the
   * tasks it held at that moment. Such a task would stay set aside until the gate closes and opens
   * again, so the actor would not run although its budget is back.
   */
  @Test
  void shouldNotSetAsideTaskWhenGateOpensWhileCheckingWhetherActorPauses() throws Exception {
    // given an exhausted gate, and an actor that blocks in the pause check so the refill can run
    // between the lock-free exhaustion check and the lock in trySetAside
    final var pauseCheckStarted = new CountDownLatch(1);
    final var releasePauseCheck = new CountDownLatch(1);
    final var task =
        cpuGroup.scheduledTask(
            new Actor("pausing") {
              @Override
              protected boolean pausesWhenCpuBudgetExhausted() {
                pauseCheckStarted.countDown();
                await(releasePauseCheck);
                return true;
              }
            });
    gate.setExhausted(true);

    // when the worker is about to set the task aside, the gate opens
    final var setAside = CompletableFuture.supplyAsync(() -> gate.trySetAside(task));
    assertThat(pauseCheckStarted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
    gate.setExhausted(false);
    releasePauseCheck.countDown();

    // then the task is not set aside, so the worker that dequeued it still runs it
    assertThat(setAside).succeedsWithin(TIMEOUT).isEqualTo(false);
    assertThat(cpuGroup.submitted).isEmpty();

    // and the gate holds nothing, so a later refill does not resubmit it a second time
    gate.setExhausted(true);
    gate.setExhausted(false);
    assertThat(cpuGroup.submitted).isEmpty();
  }

  private static Actor pausableActor() {
    return new Actor("pausing") {};
  }

  private static void await(final CountDownLatch latch) {
    try {
      if (!latch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new AssertionError("Timed out waiting for the gate to open");
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for the gate to open", e);
    }
  }
}
