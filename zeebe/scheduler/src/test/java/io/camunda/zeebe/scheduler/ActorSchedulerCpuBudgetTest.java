/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ActorSchedulerCpuBudgetTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  // long enough for an idle worker to dequeue a paused actor several times
  private static final Duration NOT_RUN_WITHIN = Duration.ofMillis(200);

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldPauseActorsButRunControlActorsAndTheirTimers(final boolean ioBound) throws Exception {
    // given
    try (final var scheduler = newScheduler("paused", 1, 1)) {
      scheduler.start();
      final var hints = ioBound ? SchedulingHints.ioBound() : SchedulingHints.cpuBound();
      scheduler.cpuBudgetGate().setExhausted(true);

      // when
      final var paused = scheduler.submitActor(new Actor() {}, hints);
      final var timerRan = new CompletableFuture<Boolean>();
      final var control =
          new ControlActor() {
            @Override
            protected void onActorStarted() {
              actor.schedule(
                  Duration.ofMillis(20), () -> timerRan.complete(actor.isCpuBudgetExhausted()));
            }
          };
      final var controlStarted = scheduler.submitActor(control, hints);

      // then
      assertThat(controlStarted).succeedsWithin(TIMEOUT);
      assertThat(timerRan).succeedsWithin(TIMEOUT).isEqualTo(true);
      assertThat(paused).failsWithin(NOT_RUN_WITHIN);

      // when
      scheduler.cpuBudgetGate().setExhausted(false);

      // then
      assertThat(paused).succeedsWithin(TIMEOUT);
    }
  }

  @Test
  void shouldRunJobsSubmittedWhilePausedOnceAndInOrderAfterRefill() throws Exception {
    // given
    try (final var scheduler = newScheduler("refill", 2, 0)) {
      scheduler.start();
      scheduler.cpuBudgetGate().setExhausted(true);
      final var paused = new Actor() {};
      final var started = scheduler.submitActor(paused);
      final List<Integer> ran = new CopyOnWriteArrayList<>();

      // when
      final var jobs =
          IntStream.range(0, 100).mapToObj(i -> paused.call(() -> ran.add(i))).toList();
      final var last = jobs.getLast();

      // then
      assertThat(last).failsWithin(NOT_RUN_WITHIN);
      assertThat(started).isNotDone();
      assertThat(ran).isEmpty();

      // when
      scheduler.cpuBudgetGate().setExhausted(false);

      // then
      assertThat(last).succeedsWithin(TIMEOUT);
      assertThat(ran).containsExactlyElementsOf(IntStream.range(0, 100).boxed().toList());
    }
  }

  @Test
  void shouldStayOpenOnceTheSchedulerStops() {
    // given
    final var scheduler = newScheduler("stopping", 1, 0);
    scheduler.start();
    scheduler.cpuBudgetGate().setExhausted(true);
    final var paused = scheduler.submitActor(new Actor() {});
    assertThat(paused).failsWithin(NOT_RUN_WITHIN);

    // when
    final var stopped = scheduler.stop();
    scheduler.cpuBudgetGate().setExhausted(true);

    // then
    assertThat(stopped).succeedsWithin(TIMEOUT);
    assertThat(scheduler.cpuBudgetGate().isExhausted()).isFalse();
  }

  @Test
  @Tag("performance")
  void shouldEnforceTwoToOneCpuRatioAndMeasureOvershoot(final TestReporter reporter)
      throws Exception {
    // The pools have the same worker-to-quota ratio and both have a continuous backlog.
    // Leave headroom below exactly 2x the quota to avoid a whole extra idle sample when
    // scheduler jitter puts repayment just over the sample boundary.
    final int largeWorkers = 4;
    final int smallWorkers = 2;
    assumeTrue(
        Runtime.getRuntime().availableProcessors() >= largeWorkers + smallWorkers + 2,
        "Requires spare cores for saturation");
    final var period = Duration.ofMillis(100);
    final var largeGroup = new ThreadGroup("two-cpus");
    final var smallGroup = new ThreadGroup("one-cpu");
    try (final var large = newScheduler(largeGroup, largeWorkers, 0);
        final var small = newScheduler(smallGroup, smallWorkers, 0);
        final var sampler = new ThreadGroupCpuSampler(period, Duration.ofSeconds(1))) {
      large.start();
      small.start();
      saturate(large);
      saturate(small);
      sampler.publishRegistrations(
          Map.of(
              "large", new Registration(largeGroup, 2, 1, large.cpuBudgetGate()),
              "small", new Registration(smallGroup, 1, 1, small.cpuBudgetGate())));
      sampler.sampleAndApplyRegistrations();
      final var largeThreads = threadsIn(largeGroup);
      final var smallThreads = threadsIn(smallGroup);
      assertThat(largeThreads).hasSize(largeWorkers);
      assertThat(smallThreads).hasSize(smallWorkers);

      final long start = System.nanoTime();
      final long largeStart = cpuNanos(largeThreads);
      final long smallStart = cpuNanos(smallThreads);
      long largeOvershoot = 0;
      long smallOvershoot = 0;
      while (System.nanoTime() - start < Duration.ofSeconds(8).toNanos()) {
        LockSupport.parkNanos(period.toNanos());
        sampler.sampleAndApplyRegistrations();
        final var largeUsage = sampler.usage("large").orElseThrow();
        final var smallUsage = sampler.usage("small").orElseThrow();
        largeOvershoot =
            Math.max(largeOvershoot, largeUsage.usedNanos() - largeUsage.budgetNanos());
        smallOvershoot =
            Math.max(smallOvershoot, smallUsage.usedNanos() - smallUsage.budgetNanos());
      }
      final long largeCpu = cpuNanos(largeThreads) - largeStart;
      final long smallCpu = cpuNanos(smallThreads) - smallStart;
      final long elapsed = System.nanoTime() - start;
      reporter.publishEntry("CPU time (ns), 2 CPU / 1 CPU", largeCpu + " / " + smallCpu);
      reporter.publishEntry("CPU ratio", Double.toString((double) largeCpu / smallCpu));
      reporter.publishEntry(
          "Maximum sample overshoot (CPU ns), 2 CPU / 1 CPU",
          largeOvershoot + " / " + smallOvershoot);
      assertThat((double) largeCpu / smallCpu).isBetween(1.9, 2.1);
      assertThat(largeOvershoot).isBetween(1L, Duration.ofMillis(500).toNanos());
      assertThat(smallOvershoot).isBetween(1L, Duration.ofMillis(500).toNanos());
      assertThat(largeCpu).isLessThanOrEqualTo(2 * elapsed + largeOvershoot);
      assertThat(smallCpu).isLessThanOrEqualTo(elapsed + smallOvershoot);
    }
  }

  private static ActorScheduler newScheduler(final String name, final int cpu, final int io) {
    return newScheduler(new ThreadGroup(name), cpu, io);
  }

  private static ActorScheduler newScheduler(final ThreadGroup group, final int cpu, final int io) {
    return ActorScheduler.newActorScheduler()
        .setSchedulerName(group.getName())
        .setActorThreadFactory(new DefaultActorThreadFactory(group.getName() + "-", group))
        .setCpuBoundActorThreadCount(cpu)
        .setIoBoundActorThreadCount(io)
        .build();
  }

  private static Thread[] threadsIn(final ThreadGroup group) {
    final var threads = new Thread[16];
    return Arrays.copyOf(threads, group.enumerate(threads, false));
  }

  private static long cpuNanos(final Thread[] threads) {
    final var bean = ManagementFactory.getThreadMXBean();
    return Arrays.stream(threads)
        .mapToLong(thread -> bean.getThreadCpuTime(thread.threadId()))
        .sum();
  }

  private static void saturate(final ActorScheduler scheduler) {
    final List<CompletableFuture<Void>> running = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      final var started = new CompletableFuture<Void>();
      running.add(started);
      scheduler.submitActor(
          new Actor() {
            @Override
            protected void onActorStarted() {
              started.complete(null);
              work();
            }

            private void work() {
              final long until = System.nanoTime() + Duration.ofMillis(2).toNanos();
              while (System.nanoTime() < until) {
                Thread.onSpinWait();
              }
              // Simulate a short I/O wait. Each worker spends about 80% of its time on CPU
              // without the gate, so both pools would still exceed their quotas.
              LockSupport.parkNanos(500_000);
              actor.run(this::work);
              actor.yieldThread();
            }
          });
    }
    assertThat(CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)))
        .succeedsWithin(TIMEOUT);
  }

  private abstract static class ControlActor extends Actor {
    @Override
    protected boolean pausesWhenCpuBudgetExhausted() {
      return false;
    }
  }
}
