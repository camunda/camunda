/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.cpu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.camunda.zeebe.scheduler.CpuBudgetGate;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Target;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.Meter.Type;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

final class CpuBudgetMetricsTest {

  private static final String TENANT = "tenant-a";
  private static final Duration PERIOD = Duration.ofMillis(100);
  private static final Duration MAX_REPAY_TIME = Duration.ofSeconds(1);

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final CpuBudgetMetrics metrics = new CpuBudgetMetrics(registry);
  private final Map<Long, Long> fakeCpuNanos = new ConcurrentHashMap<>();
  private final CountDownLatch release = new CountDownLatch(1);
  private final List<Thread> threads = new ArrayList<>();
  private long nowNanos;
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
  void shouldRecordUsedCpuDebtBlockedTimeAndPeriodsAcrossSamples() {
    // given - 0.5 CPU budget => 50 ms CPU per 100 ms period
    final var group = new ThreadGroup(TENANT);
    final var thread = startParkedThread(group);
    final var poolMetrics = metrics.register(TENANT);
    poolMetrics.setLimitCpus(0.5);
    sampler.publishRegistrations(
        Map.of(
            TENANT, new Registration(new Target(group, 1, new CpuBudgetGate()), 0.5, poolMetrics)));
    sampler.sampleAndApplyRegistrations();

    // when - period 1: open, burns 150 ms CPU against 50 ms budget -> 100 ms debt generated
    setCpu(thread, millis(150));
    sampleAfter(PERIOD);

    // then - period 1 was not blocked; blocking starts after period 1
    assertThat(limitGauge(TENANT)).isEqualTo(0.5);
    assertThat(counter(CpuBudgetMetricsDoc.USED, TENANT)).isCloseTo(0.15, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.DEBT, TENANT)).isCloseTo(0.10, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED, TENANT)).isZero();
    assertThat(counter(CpuBudgetMetricsDoc.PERIODS, TENANT)).isEqualTo(1.0);
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS, TENANT)).isZero();

    // when - period 2: blocked, uses 0 CPU, repays 50 ms -> 50 ms debt left
    sampleAfter(PERIOD);

    // then
    assertThat(counter(CpuBudgetMetricsDoc.USED, TENANT)).isCloseTo(0.15, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.DEBT, TENANT)).isCloseTo(0.10, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED, TENANT)).isCloseTo(0.10, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.PERIODS, TENANT)).isEqualTo(2.0);
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS, TENANT)).isEqualTo(1.0);

    // when - period 3: blocked, uses 0 CPU, repays remaining 50 ms -> unblocks at end of period
    sampleAfter(PERIOD);

    // then
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED, TENANT)).isCloseTo(0.20, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.PERIODS, TENANT)).isEqualTo(3.0);
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS, TENANT)).isEqualTo(2.0);

    // when - period 4: open again, uses 30 ms within 50 ms budget -> no new debt, not blocked
    setCpu(thread, millis(180));
    sampleAfter(PERIOD);

    // then
    assertThat(counter(CpuBudgetMetricsDoc.USED, TENANT)).isCloseTo(0.18, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.DEBT, TENANT)).isCloseTo(0.10, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED, TENANT)).isCloseTo(0.20, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.PERIODS, TENANT)).isEqualTo(4.0);
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS, TENANT)).isEqualTo(2.0);
  }

  @Test
  void shouldContinueRecordingGeneratedDebtWhenDebtIsClampedAtMaxRepayTime() {
    // given - 0.5 CPU with 1 s max repay time => maxDebt = 500 ms
    final var group = new ThreadGroup(TENANT);
    final var thread = startParkedThread(group);
    final var poolMetrics = metrics.register(TENANT);
    poolMetrics.setLimitCpus(0.5);
    sampler.publishRegistrations(
        Map.of(
            TENANT, new Registration(new Target(group, 1, new CpuBudgetGate()), 0.5, poolMetrics)));
    sampler.sampleAndApplyRegistrations();

    // when - period 1 pins debt at 500 ms (650 ms used - 50 ms budget = 600 ms overshoot)
    setCpu(thread, millis(650));
    sampleAfter(PERIOD);
    // period 2 still burns 200 ms against 50 ms budget while pinned (150 ms overshoot)
    setCpu(thread, millis(850));
    sampleAfter(PERIOD);

    // then - generated debt counter records all overshoot even while debtNanos is clamped
    assertThat(counter(CpuBudgetMetricsDoc.DEBT, TENANT)).isCloseTo(0.75, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS, TENANT)).isEqualTo(1.0);
  }

  @Test
  void shouldRecordActualElapsedTimeWhenBlockedSampleRunsLate() {
    // given
    final var group = new ThreadGroup(TENANT);
    final var thread = startParkedThread(group);
    final var poolMetrics = metrics.register(TENANT);
    poolMetrics.setLimitCpus(1.0);
    sampler.publishRegistrations(
        Map.of(
            TENANT, new Registration(new Target(group, 1, new CpuBudgetGate()), 1.0, poolMetrics)));
    sampler.sampleAndApplyRegistrations();

    // when - enter debt, then next sample fires late after 250 ms
    setCpu(thread, millis(500));
    sampleAfter(PERIOD);
    sampleAfter(Duration.ofMillis(250));

    // then
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED, TENANT)).isCloseTo(0.25, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS, TENANT)).isEqualTo(1.0);
    assertThat(counter(CpuBudgetMetricsDoc.PERIODS, TENANT)).isEqualTo(2.0);
  }

  @Test
  void shouldRemoveAndReRegisterMetersCleanlyOnLifecycleChanges() {
    // given
    final var first = metrics.register(TENANT);
    first.setLimitCpus(0.5);
    first.record(millis(100), millis(50), 0, false);
    assertThat(metrics.register(TENANT)).isSameAs(first);
    assertThat(limitGauge(TENANT)).isEqualTo(0.5);
    assertThat(counter(CpuBudgetMetricsDoc.USED, TENANT)).isCloseTo(0.10, within(1e-9));

    // when - remove tenant
    metrics.remove(TENANT);

    // then - all 6 meters are removed
    for (final var doc : CpuBudgetMetricsDoc.values()) {
      assertThat(registry.find(doc.getName()).tag(physicalTenantTag(), TENANT).meters()).isEmpty();
    }

    // when - tenant returns with a new PoolMetrics instance
    final var second = metrics.register(TENANT);
    second.setLimitCpus(1.25);
    second.record(millis(20), 0, 0, false);

    // then - meters bind to the new instance
    assertThat(second).isNotSameAs(first);
    assertThat(limitGauge(TENANT)).isEqualTo(1.25);
    assertThat(counter(CpuBudgetMetricsDoc.USED, TENANT)).isCloseTo(0.02, within(1e-9));
    assertThat(counter(CpuBudgetMetricsDoc.PERIODS, TENANT)).isEqualTo(1.0);

    // when - close removes all remaining meters
    metrics.register("tenant-b");
    metrics.close();

    // then
    assertThat(registry.getMeters()).isEmpty();
  }

  @Test
  void shouldDocumentAllCpuBudgetMetricsWithCamundaPrefixAndPhysicalTenantTag() {
    // when
    final var poolMetrics = metrics.register(TENANT);
    poolMetrics.setLimitCpus(1.0);

    // then
    for (final var doc : CpuBudgetMetricsDoc.values()) {
      assertThat(doc.getName()).startsWith("camunda.cpu.budget.");
      assertThat(doc.getDescription()).isNotBlank();
      assertThat(doc.getKeyNames()).containsExactly(PartitionKeyNames.PHYSICAL_TENANT);

      final var meter = registry.find(doc.getName()).tag(physicalTenantTag(), TENANT).meter();
      assertThat(meter).as("registered meter for %s", doc.getName()).isNotNull();
      assertThat(meter.getId().getType()).isEqualTo(doc.getType());
      assertThat(meter.getId().getBaseUnit()).isEqualTo(doc.getBaseUnit());
    }
    assertThat(CpuBudgetMetricsDoc.USED.getType()).isEqualTo(Type.COUNTER);
    assertThat(CpuBudgetMetricsDoc.USED.getBaseUnit()).isEqualTo("seconds");
    assertThat(CpuBudgetMetricsDoc.LIMIT.getType()).isEqualTo(Type.GAUGE);
    assertThat(CpuBudgetMetricsDoc.LIMIT.getBaseUnit()).isEqualTo("cpus");
    assertThat(CpuBudgetMetricsDoc.DEBT.getType()).isEqualTo(Type.COUNTER);
    assertThat(CpuBudgetMetricsDoc.DEBT.getBaseUnit()).isEqualTo("seconds");
    assertThat(CpuBudgetMetricsDoc.BLOCKED.getType()).isEqualTo(Type.COUNTER);
    assertThat(CpuBudgetMetricsDoc.BLOCKED.getBaseUnit()).isEqualTo("seconds");
    assertThat(CpuBudgetMetricsDoc.PERIODS.getType()).isEqualTo(Type.COUNTER);
    assertThat(CpuBudgetMetricsDoc.BLOCKED_PERIODS.getType()).isEqualTo(Type.COUNTER);
  }

  private double counter(final CpuBudgetMetricsDoc doc, final String tenant) {
    return registry.get(doc.getName()).tag(physicalTenantTag(), tenant).functionCounter().count();
  }

  private double limitGauge(final String tenant) {
    return registry
        .get(CpuBudgetMetricsDoc.LIMIT.getName())
        .tag(physicalTenantTag(), tenant)
        .gauge()
        .value();
  }

  private static String physicalTenantTag() {
    return PartitionKeyNames.PHYSICAL_TENANT.asString();
  }

  private void sampleAfter(final Duration elapsed) {
    nowNanos += elapsed.toNanos();
    sampler.sampleAndApplyRegistrations();
  }

  private Thread startParkedThread(final ThreadGroup group) {
    final var started = new CountDownLatch(1);
    final var thread =
        new Thread(
            group,
            () -> {
              started.countDown();
              try {
                release.await();
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    thread.setDaemon(true);
    thread.start();
    try {
      started.await();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
    threads.add(thread);
    fakeCpuNanos.put(thread.threadId(), 0L);
    return thread;
  }

  private void setCpu(final Thread thread, final long nanos) {
    fakeCpuNanos.put(thread.threadId(), nanos);
  }

  private long[] fakeCpuNanosOf(final long[] ids) {
    final var result = new long[ids.length];
    for (int i = 0; i < ids.length; i++) {
      result[i] = fakeCpuNanos.getOrDefault(ids[i], -1L);
    }
    return result;
  }

  private static long millis(final long millis) {
    return Duration.ofMillis(millis).toNanos();
  }
}
