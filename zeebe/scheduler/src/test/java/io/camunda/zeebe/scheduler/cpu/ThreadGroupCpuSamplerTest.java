/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.cpu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.management.ThreadMXBean;
import io.camunda.zeebe.scheduler.CpuBudgetGate;
import io.camunda.zeebe.scheduler.CpuBudgetScheduledThreadPoolExecutor;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Target;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ThreadGroupCpuSamplerTest {

  private static final String GROUP_ID = "group-a";
  private static final Duration PERIOD = Duration.ofMillis(100);
  private static final Duration MAX_REPAY_TIME = Duration.ofSeconds(1);

  private final Map<Long, Long> fakeCpuNanos = new ConcurrentHashMap<>();
  private final Map<ThreadGroup, CpuBudgetGate> gatesByGroup = new IdentityHashMap<>();
  private final CountDownLatch release = new CountDownLatch(1);
  private final List<Thread> threads = new ArrayList<>();
  private long nowNanos;
  private boolean failReads;
  private final ThreadGroupCpuSampler sampler =
      new ThreadGroupCpuSampler(PERIOD, MAX_REPAY_TIME, this::fakeCpuNanosOf, 64, () -> nowNanos);

  @AfterEach
  void tearDown() throws InterruptedException {
    sampler.close();
    release.countDown();
    for (final var thread : threads) {
      thread.join(10_000);
    }
  }

  @Test
  void shouldCloseTheGateOfAGroupWithDebtUntilItIsRepaid() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    final var gate = new CpuBudgetGate();
    sampler.publishRegistrations(Map.of(GROUP_ID, new Registration(new Target(group, 1, gate), 1)));
    sampler.sampleAndApplyRegistrations();

    // when
    setCpu(thread, millis(250));
    sampleAfter(PERIOD);
    final boolean withDebt = gate.isExhausted();
    sampleAfter(PERIOD);
    final boolean whileRepaying = gate.isExhausted();
    sampleAfter(Duration.ofMillis(50));

    // then - 150 ms of debt, repaid at 1 CPU after 150 ms
    assertThat(withDebt).isTrue();
    assertThat(whileRepaying).isTrue();
    assertThat(gate.isExhausted()).isFalse();
  }

  @Test
  void shouldChargeBackgroundOvershootAndDelayTheNextTaskUntilDebtRepaid() throws Exception {
    final var group = new ThreadGroup(GROUP_ID);
    final var gate = new CpuBudgetGate();
    final var worker = new CompletableFuture<Thread>();
    final var executor =
        new CpuBudgetScheduledThreadPoolExecutor(
            group,
            gate,
            1,
            runnable -> {
              final var thread = new Thread(group, runnable, "background");
              worker.complete(thread);
              return thread;
            },
            new ScheduledThreadPoolExecutor.AbortPolicy());
    try {
      executor.prestartCoreThread();
      final var thread = worker.get(5, TimeUnit.SECONDS);
      sampler.publishRegistrations(
          Map.of(GROUP_ID, new Registration(new Target(group, 1, gate), 1)));
      sampler.sampleAndApplyRegistrations();

      // Simulate 250 ms of CPU consumed by a single task in a 100 ms period.
      executor.submit(() -> setCpu(Thread.currentThread(), millis(250))).get(5, TimeUnit.SECONDS);
      sampleAfter(PERIOD);
      assertThat(sampler.usage(GROUP_ID).orElseThrow().debtNanos()).isEqualTo(millis(150));
      final var next = executor.submit(() -> 42);
      Awaitility.await()
          .until(
              () ->
                  Arrays.stream(thread.getStackTrace())
                      .anyMatch(frame -> frame.getMethodName().equals("awaitOpen")));
      sampleAfter(PERIOD);
      assertThat(sampler.usage(GROUP_ID).orElseThrow().debtNanos()).isEqualTo(millis(50));
      assertThat(next.isDone()).isFalse();

      sampleAfter(PERIOD);
      assertThat(next.get(5, TimeUnit.SECONDS)).isEqualTo(42);
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void shouldOpenTheGateOfARemovedOrReplacedRegistration() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    final var gate = new CpuBudgetGate();
    final var replacementGroup = new ThreadGroup(GROUP_ID);
    final var replacementThread = startParkedThread(replacementGroup);
    final var replacementGate = new CpuBudgetGate();
    sampler.publishRegistrations(Map.of(GROUP_ID, new Registration(new Target(group, 1, gate), 1)));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(500));
    sampleAfter(PERIOD);
    assertThat(gate.isExhausted()).isTrue();

    // when
    sampler.publishRegistrations(
        Map.of(GROUP_ID, new Registration(new Target(replacementGroup, 2, replacementGate), 1)));
    sampler.sampleAndApplyRegistrations();
    final boolean replacedGateExhausted = gate.isExhausted();
    setCpu(thread, millis(1_000));
    setCpu(replacementThread, millis(250));
    sampleAfter(PERIOD);

    // then - only the replacement is charged from now on
    assertThat(replacedGateExhausted).isFalse();
    assertThat(gate.isExhausted()).isFalse();
    assertThat(replacementGate.isExhausted()).isTrue();
  }

  @Test
  void shouldOpenAllGatesOnClose() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    final var gate = new CpuBudgetGate();
    sampler.publishRegistrations(Map.of(GROUP_ID, new Registration(new Target(group, 1, gate), 1)));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(500));
    sampleAfter(PERIOD);
    assertThat(gate.isExhausted()).isTrue();

    // when
    sampler.close();

    // then
    assertThat(gate.isExhausted()).isFalse();
  }

  @Test
  void shouldChargeRealCpuTimeOfAllThreadsOfGroup() throws Exception {
    try (final var realSampler = new ThreadGroupCpuSampler(PERIOD, MAX_REPAY_TIME)) {
      // given
      final var group = new ThreadGroup(GROUP_ID);
      final var burn = Duration.ofMillis(200);
      final var burned = new CountDownLatch(2);
      realSampler.publishRegistrations(registration(group, 1, 1));
      realSampler.sampleAndApplyRegistrations();
      for (int i = 0; i < 2; i++) {
        startThread(
            group,
            () -> {
              final var bean = ManagementFactory.getThreadMXBean();
              final var target = bean.getCurrentThreadCpuTime() + burn.toNanos();
              while (bean.getCurrentThreadCpuTime() < target) {
                Thread.onSpinWait();
              }
              burned.countDown();
              awaitRelease();
            });
      }
      assertThat(burned.await(30, TimeUnit.SECONDS)).isTrue();

      // when
      realSampler.sampleAndApplyRegistrations();

      // then
      final var expected = burn.multipliedBy(2);
      assertThat(realSampler.usage(GROUP_ID).orElseThrow().usedNanos())
          .isBetween(expected.toNanos(), expected.plusMillis(100).toNanos());
    }
  }

  @Test
  void shouldChargeAllThreadsWhenTheThreadBufferMustGrow() {
    // given
    try (final var tiny =
        new ThreadGroupCpuSampler(
            PERIOD, MAX_REPAY_TIME, this::fakeCpuNanosOf, 1, () -> nowNanos)) {
      final var group = new ThreadGroup(GROUP_ID);
      final var first = startParkedThread(group);
      final var second = startParkedThread(group);
      tiny.publishRegistrations(registration(group, 1, 1));
      tiny.sampleAndApplyRegistrations();

      // when
      setCpu(first, millis(10));
      setCpu(second, millis(20));
      nowNanos += PERIOD.toNanos();
      tiny.sampleAndApplyRegistrations();

      // then
      assertThat(tiny.usage(GROUP_ID).orElseThrow().usedNanos()).isEqualTo(millis(30));
    }
  }

  @Test
  void shouldMeasureFromRegistrationThenChargeOnlyNewCpuTime() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var busy = startParkedThread(group);
    final var idle = startParkedThread(group);
    setCpu(busy, millis(500));
    nowNanos = millis(50);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();
    assertThat(sampler.usage(GROUP_ID)).isEmpty();

    // when
    setCpu(busy, millis(520));
    sampleAfter(PERIOD.dividedBy(2));
    final var first = sampler.usage(GROUP_ID).orElseThrow();

    final var newcomer = startParkedThread(group);
    setCpu(idle, millis(5));
    setCpu(newcomer, millis(40));
    sampleAfter(PERIOD);
    final var second = sampler.usage(GROUP_ID).orElseThrow();

    // then
    assertThat(first).isEqualTo(new CpuUsage(millis(20), millis(50), 0));
    assertThat(second.usedNanos()).isEqualTo(millis(45));
  }

  @Test
  void shouldChargeEachThreadToTheRegisteredGroupItBelongsTo() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var otherGroup = new ThreadGroup("group-b");
    final var inSubgroup = startParkedThread(new ThreadGroup(group, "subgroup"));
    final var inOtherGroup = startParkedThread(otherGroup);
    final var outside = startParkedThread(null);
    sampler.publishRegistrations(
        Map.of(
            GROUP_ID,
            new Registration(new Target(group, 1, new CpuBudgetGate()), 1),
            "group-b",
            new Registration(new Target(otherGroup, 1, new CpuBudgetGate()), 1)));
    sampler.sampleAndApplyRegistrations();

    // when
    setCpu(inSubgroup, millis(10));
    setCpu(inOtherGroup, millis(20));
    setCpu(outside, millis(100));
    sampleAfter(PERIOD);

    // then
    assertThat(sampler.usage(GROUP_ID).orElseThrow().usedNanos()).isEqualTo(millis(10));
    assertThat(sampler.usage("group-b").orElseThrow().usedNanos()).isEqualTo(millis(20));
  }

  @Test
  void shouldChargeThreadsOutsideTheSamplerConstructionBranch() throws Exception {
    // given
    final var constructionGroup =
        new ThreadGroup(new ThreadGroup("sampler-branch"), "sampler-constructor");
    final var tenantGroup = new ThreadGroup("sibling-tenant-branch");
    final var tenantThread = startParkedThread(tenantGroup);
    final var construction =
        new FutureTask<>(
            () ->
                new ThreadGroupCpuSampler(
                    PERIOD, MAX_REPAY_TIME, this::fakeCpuNanosOf, 64, () -> nowNanos));
    startThread(constructionGroup, construction);
    try (final var nestedSampler = construction.get(10, TimeUnit.SECONDS)) {
      nestedSampler.publishRegistrations(registration(tenantGroup, 1, 1));
      nestedSampler.sampleAndApplyRegistrations();

      // when
      setCpu(tenantThread, millis(30));
      nowNanos += PERIOD.toNanos();
      nestedSampler.sampleAndApplyRegistrations();

      // then
      assertThat(nestedSampler.usage(GROUP_ID)).contains(new CpuUsage(millis(30), millis(100), 0));
    }
  }

  @Test
  void shouldChargeAThreadOnlyFromItsFirstReadAfterAFailedOne() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var readable = startParkedThread(group);
    final var unreadable = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();

    // when - e.g. thread CPU time measurement is disabled, then enabled again
    setCpu(readable, millis(10));
    setCpu(unreadable, -1);
    sampleAfter(PERIOD);
    final var whileUnreadable = sampler.usage(GROUP_ID).orElseThrow();
    setCpu(unreadable, millis(500));
    sampleAfter(PERIOD);
    final var firstRead = sampler.usage(GROUP_ID).orElseThrow();
    setCpu(unreadable, millis(530));
    sampleAfter(PERIOD);
    final var secondRead = sampler.usage(GROUP_ID).orElseThrow();

    // then
    assertThat(whileUnreadable.usedNanos()).isEqualTo(millis(10));
    assertThat(firstRead.usedNanos()).isZero();
    assertThat(secondRead.usedNanos()).isEqualTo(millis(30));
  }

  @Test
  void shouldCarryDebtButNotBankUnusedBudget() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();
    sampleAfter(PERIOD);
    final var afterIdle = sampler.usage(GROUP_ID).orElseThrow();

    // when
    setCpu(thread, millis(150));
    sampleAfter(PERIOD);
    final var afterOvershoot = sampler.usage(GROUP_ID).orElseThrow();
    setCpu(thread, millis(250));
    sampleAfter(PERIOD);
    final var afterExactBudget = sampler.usage(GROUP_ID).orElseThrow();
    setCpu(thread, millis(280));
    sampleAfter(PERIOD);
    final var afterUndershoot = sampler.usage(GROUP_ID).orElseThrow();

    // then
    assertThat(afterIdle.debtNanos()).isZero();
    assertThat(afterOvershoot.debtNanos()).isEqualTo(millis(50));
    assertThat(afterExactBudget.debtNanos()).isEqualTo(millis(50));
    assertThat(afterUndershoot.debtNanos()).isZero();
  }

  @Test
  void shouldCapDebtAtWhatTheGroupRepaysWithinTheMaxRepayTime() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 0.5, 1));
    sampler.sampleAndApplyRegistrations();

    // when
    setCpu(thread, millis(5_000));
    sampleAfter(PERIOD);
    final var afterOvershoot = sampler.usage(GROUP_ID).orElseThrow();
    sampleAfter(MAX_REPAY_TIME);
    final var afterMaxRepayTime = sampler.usage(GROUP_ID).orElseThrow();

    // then - 1 s of repay time at a quota of 0.5 CPUs
    assertThat(afterOvershoot.debtNanos()).isEqualTo(millis(500));
    assertThat(afterMaxRepayTime.debtNanos()).isZero();
  }

  @Test
  void shouldApplyFractionalQuotaToAllElapsedTimeWhenSampleIsLate() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1.5, 1));
    sampler.sampleAndApplyRegistrations();
    sampleAfter(PERIOD);

    // when
    setCpu(thread, millis(250));
    sampleAfter(PERIOD.multipliedBy(3));

    // then
    assertThat(sampler.usage(GROUP_ID).orElseThrow())
        .isEqualTo(new CpuUsage(millis(250), millis(450), 0));
  }

  @Test
  void shouldRegisterAGroupAgainAfterApplyingItsRemoval() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(150));
    sampleAfter(PERIOD);

    // when
    sampler.publishRegistrations(Map.of());
    sampler.sampleAndApplyRegistrations();
    final var afterRemoval = sampler.usage(GROUP_ID);
    sampler.publishRegistrations(registration(group, 1, 2));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(160));
    sampleAfter(PERIOD);

    // then
    assertThat(afterRemoval).isEmpty();
    assertThat(sampler.usage(GROUP_ID)).contains(new CpuUsage(millis(10), millis(100), 0));
  }

  @Test
  void shouldClearUsageAndIgnoreRegistrationsAfterClose() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(150));
    sampleAfter(PERIOD);
    assertThat(sampler.usage(GROUP_ID)).isPresent();

    // when
    sampler.close();
    sampler.publishRegistrations(registration(group, 1, 2));
    sampleAfter(PERIOD);
    sampleAfter(PERIOD);

    // then
    assertThat(sampler.usage(GROUP_ID)).isEmpty();
  }

  @Test
  void shouldPublishDuringAReadAndApplyTheLatestQuotaAfterAttribution() throws Exception {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    final var readStarted = new CompletableFuture<Void>();
    final var resumeRead = new CompletableFuture<Void>();
    final var reads = new AtomicInteger();
    try (final var accounting =
            new ThreadGroupCpuSampler(
                PERIOD,
                MAX_REPAY_TIME,
                ids -> {
                  if (reads.incrementAndGet() == 3) {
                    readStarted.complete(null);
                    resumeRead.join();
                  }
                  return fakeCpuNanosOf(ids);
                },
                64,
                () -> nowNanos);
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      accounting.publishRegistrations(registration(group, 1, 1));
      accounting.sampleAndApplyRegistrations();
      setCpu(thread, millis(150));
      nowNanos += PERIOD.toNanos();
      accounting.sampleAndApplyRegistrations();

      // when
      setCpu(thread, millis(320));
      nowNanos += PERIOD.toNanos();
      final var inFlight = executor.submit(accounting::sampleAndApplyRegistrations);
      try {
        readStarted.get(10, TimeUnit.SECONDS);
        executor
            .submit(
                () -> {
                  accounting.publishRegistrations(registration(group, 0.5, 1));
                  accounting.publishRegistrations(registration(group, 2, 1));
                })
            .get(10, TimeUnit.SECONDS);
      } finally {
        resumeRead.complete(null);
      }
      inFlight.get(10, TimeUnit.SECONDS);

      // then
      assertThat(accounting.usage(GROUP_ID))
          .contains(new CpuUsage(millis(170), millis(100), millis(120)));
      setCpu(thread, millis(430));
      nowNanos += PERIOD.toNanos();
      accounting.sampleAndApplyRegistrations();
      assertThat(accounting.usage(GROUP_ID))
          .contains(new CpuUsage(millis(110), millis(200), millis(30)));
    }
  }

  @Test
  void shouldResetTheBaselineWhenRemovalAndReregistrationAreCoalesced() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(150));
    sampleAfter(PERIOD);
    assertThat(sampler.usage(GROUP_ID))
        .contains(new CpuUsage(millis(150), millis(100), millis(50)));

    // when
    sampler.publishRegistrations(Map.of());
    sampler.publishRegistrations(registration(group, 1, 2));
    sampler.sampleAndApplyRegistrations();

    // then
    assertThat(sampler.usage(GROUP_ID)).isEmpty();
    setCpu(thread, millis(160));
    sampleAfter(PERIOD);
    assertThat(sampler.usage(GROUP_ID)).contains(new CpuUsage(millis(10), millis(100), 0));
  }

  @Test
  void shouldReplaceRegistrationsWhenTwoGroupsSwapIds() {
    // given
    final var first = new ThreadGroup(GROUP_ID);
    final var secondId = "swap-destination";
    final var second = new ThreadGroup(secondId);
    final var firstThread = startParkedThread(first);
    final var secondThread = startParkedThread(second);
    sampler.publishRegistrations(
        Map.of(
            GROUP_ID,
            new Registration(new Target(first, 1, new CpuBudgetGate()), 1),
            secondId,
            new Registration(new Target(second, 1, new CpuBudgetGate()), 1)));
    sampler.sampleAndApplyRegistrations();
    setCpu(firstThread, millis(150));
    setCpu(secondThread, millis(200));
    sampleAfter(PERIOD);

    // when
    sampler.publishRegistrations(
        Map.of(
            GROUP_ID,
            new Registration(new Target(second, 1, new CpuBudgetGate()), 1),
            secondId,
            new Registration(new Target(first, 1, new CpuBudgetGate()), 1)));
    sampler.sampleAndApplyRegistrations();
    setCpu(firstThread, millis(160));
    setCpu(secondThread, millis(230));
    sampleAfter(PERIOD);

    // then
    assertThat(sampler.usage(GROUP_ID)).contains(new CpuUsage(millis(30), millis(100), 0));
    assertThat(sampler.usage(secondId)).contains(new CpuUsage(millis(10), millis(100), 0));
  }

  @Test
  void shouldApplyRemovalsEvenWhenAttributionFails() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    sampler.publishRegistrations(registration(group, 1, 1));
    sampler.sampleAndApplyRegistrations();
    setCpu(thread, millis(150));
    sampleAfter(PERIOD);
    assertThat(sampler.usage(GROUP_ID)).isPresent();

    // when
    sampler.publishRegistrations(Map.of());
    failReads = true;
    assertThatThrownBy(sampler::sampleAndApplyRegistrations)
        .isInstanceOf(IllegalStateException.class);

    // then
    assertThat(sampler.usage(GROUP_ID)).isEmpty();
  }

  @Test
  void shouldRetryABaselineThatCouldNotBeReadWithoutANewPublication() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    setCpu(thread, millis(500));
    sampler.publishRegistrations(registration(group, 1, 1));
    failReads = true;
    sampler.sampleAndApplyRegistrations();

    // when
    failReads = false;
    sampleAfter(PERIOD);
    setCpu(thread, millis(530));
    sampleAfter(PERIOD);

    // then
    assertThat(sampler.usage(GROUP_ID)).contains(new CpuUsage(millis(30), millis(100), 0));
  }

  @Test
  void shouldKeepAPublicationThatArrivesWhileApplyingThePreviousOne() throws Exception {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    final var baselineStarted = new CompletableFuture<Void>();
    final var resumeBaseline = new CompletableFuture<Void>();
    try (final var accounting =
            new ThreadGroupCpuSampler(
                PERIOD,
                MAX_REPAY_TIME,
                ids -> {
                  baselineStarted.complete(null);
                  resumeBaseline.join();
                  return fakeCpuNanosOf(ids);
                },
                64,
                () -> nowNanos);
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      accounting.publishRegistrations(registration(group, 1, 1));

      // when
      final var inFlight = executor.submit(accounting::sampleAndApplyRegistrations);
      try {
        baselineStarted.get(10, TimeUnit.SECONDS);
        executor.submit(() -> accounting.publishRegistrations(Map.of())).get(10, TimeUnit.SECONDS);
      } finally {
        resumeBaseline.complete(null);
      }
      inFlight.get(10, TimeUnit.SECONDS);

      // then
      setCpu(thread, millis(150));
      nowNanos += PERIOD.toNanos();
      accounting.sampleAndApplyRegistrations();
      assertThat(accounting.usage(GROUP_ID)).isEmpty();
    }
  }

  @Test
  void shouldPreserveDebtAndSwitchRecorderWhenTargetIsUnchanged() {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var thread = startParkedThread(group);
    final var target = new Target(group, 1, new CpuBudgetGate());
    final var firstCalls = new AtomicInteger();
    final var secondCalls = new AtomicInteger();
    sampler.publishRegistrations(
        Map.of(
            GROUP_ID,
            new Registration(
                target, 1, (used, debt, blocked, isBlocked) -> firstCalls.incrementAndGet())));
    sampler.sampleAndApplyRegistrations();

    // when - period 1 generates 50 ms debt under the first recorder, then applies the second
    setCpu(thread, millis(150));
    sampler.publishRegistrations(
        Map.of(
            GROUP_ID,
            new Registration(
                target, 1, (used, debt, blocked, isBlocked) -> secondCalls.incrementAndGet())));
    sampleAfter(PERIOD);
    setCpu(thread, millis(230));
    sampleAfter(PERIOD);

    // then - period 2 runs with the new recorder while carrying over the 50 ms debt (50 + 80 - 100)
    assertThat(firstCalls).hasValue(1);
    assertThat(secondCalls).hasValue(1);
    assertThat(sampler.usage(GROUP_ID)).contains(new CpuUsage(millis(80), millis(100), millis(30)));
  }

  private Map<String, Registration> registration(
      final ThreadGroup group, final double quota, final long generation) {
    return Map.of(
        GROUP_ID,
        new Registration(
            new Target(
                group,
                generation,
                gatesByGroup.computeIfAbsent(group, ignored -> new CpuBudgetGate())),
            quota));
  }

  @Test
  void shouldRejectPublishingTheSameGroupUnderDifferentIds() {
    // given
    final var group = new ThreadGroup("duplicate-published-group");
    final var registration = new Registration(new Target(group, 1, new CpuBudgetGate()), 1);
    final var desired = Map.of("first-id", registration, "second-id", registration);

    // when - then
    assertThatThrownBy(() -> sampler.publishRegistrations(desired))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("A thread group cannot be registered under multiple ids");
  }

  @ParameterizedTest
  @ValueSource(doubles = {0, -1, Double.NaN, Double.POSITIVE_INFINITY})
  void shouldRejectAnInvalidRegistrationQuota(final double quota) {
    // given
    final var group = new ThreadGroup("invalid-registration-quota");

    // when - then
    assertThatThrownBy(() -> new Registration(new Target(group, 1, new CpuBudgetGate()), quota))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("the quota must be a positive number of CPUs");
  }

  @Test
  void shouldRejectCpuTimeSourceWhenMeasurementIsDisabled() {
    // given
    final var bean = mock(ThreadMXBean.class);
    when(bean.isThreadCpuTimeSupported()).thenReturn(true);
    when(bean.isThreadCpuTimeEnabled()).thenReturn(false);

    // when - then
    assertThatThrownBy(() -> ThreadGroupCpuSampler.cpuTimeSourceOf(bean))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldNotChargeSamplingThreadToGroupOfCaller() throws Exception {
    // given
    final var group = new ThreadGroup(GROUP_ID);
    final var reads = new AtomicInteger();
    // every matched thread appears to use CPU between two reads
    try (final var started =
        startedSampler(
            ids -> {
              final var cpuNanos = new long[ids.length];
              Arrays.fill(cpuNanos, reads.incrementAndGet());
              return cpuNanos;
            })) {
      final var starter = startThread(group, started::start);
      assertThat(starter.join(Duration.ofSeconds(10))).isTrue();

      // when
      started.publishRegistrations(registration(group, 1, 1));

      // then
      Awaitility.await()
          .untilAsserted(
              () ->
                  assertThat(started.usage(GROUP_ID))
                      .hasValueSatisfying(usage -> assertThat(usage.usedNanos()).isZero()));
    }
  }

  @Test
  void shouldKeepSamplingAfterFailingSample() {
    // given
    final var calls = new AtomicInteger();
    try (final var flaky =
        startedSampler(
            ids -> {
              // the first call reads the baseline at registration
              final int call = calls.incrementAndGet();
              if (call == 2) {
                throw new IllegalStateException("expected failure");
              }
              final var cpuNanos = new long[ids.length];
              Arrays.fill(cpuNanos, millis(10) * call);
              return cpuNanos;
            })) {
      final var group = new ThreadGroup(GROUP_ID);
      startParkedThread(group);
      flaky.publishRegistrations(registration(group, 1, 1));

      // when
      flaky.start();

      // then
      Awaitility.await()
          .untilAsserted(
              () ->
                  assertThat(flaky.usage(GROUP_ID))
                      .hasValueSatisfying(
                          usage -> assertThat(usage.usedNanos()).isEqualTo(millis(10))));
    }
  }

  private static ThreadGroupCpuSampler startedSampler(final UnaryOperator<long[]> source) {
    return new ThreadGroupCpuSampler(
        Duration.ofMillis(10), MAX_REPAY_TIME, source, 64, System::nanoTime);
  }

  private void sampleAfter(final Duration elapsed) {
    nowNanos += elapsed.toNanos();
    sampler.sampleAndApplyRegistrations();
  }

  private long[] fakeCpuNanosOf(final long[] ids) {
    if (failReads) {
      throw new IllegalStateException("expected failure");
    }
    final var cpuNanos = new long[ids.length];
    for (int i = 0; i < ids.length; i++) {
      cpuNanos[i] = fakeCpuNanos.getOrDefault(ids[i], 0L);
    }
    return cpuNanos;
  }

  private void setCpu(final Thread thread, final long nanos) {
    fakeCpuNanos.put(thread.threadId(), nanos);
  }

  private static long millis(final long millis) {
    return TimeUnit.MILLISECONDS.toNanos(millis);
  }

  private Thread startParkedThread(final ThreadGroup group) {
    return startThread(group, this::awaitRelease);
  }

  private Thread startThread(final ThreadGroup group, final Runnable runnable) {
    final var thread = new Thread(group, runnable);
    threads.add(thread);
    thread.start();
    return thread;
  }

  private void awaitRelease() {
    try {
      release.await();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
