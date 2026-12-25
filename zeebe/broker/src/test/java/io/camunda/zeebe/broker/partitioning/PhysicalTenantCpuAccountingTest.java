/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.CpuBudgetGate;
import io.camunda.zeebe.scheduler.cpu.CpuBudgetMetricsDoc;
import io.camunda.zeebe.scheduler.cpu.CpuUsage;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class PhysicalTenantCpuAccountingTest {

  private static final String TENANT = "tenanta";
  private static final MemberId LOCAL = MemberId.from("0");
  private static final MemberId REMOTE = MemberId.from("1");
  private static final double SHARE = 0.25;

  private final PhysicalTenantActorSchedulers schedulers =
      mock(PhysicalTenantActorSchedulers.class);
  private final ThreadGroupCpuSampler sampler = mock(ThreadGroupCpuSampler.class);
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final TenantScheduler pool = newPool();

  @Test
  void shouldReportLocalBudgetsBeforePoolsStartAndClearAlertAtCapacity() {
    try (final var accounting = accountingWithReplicas(7)) {
      assertThat(brokerGauge(BrokerCpuMetricsDoc.CAPACITY)).isEqualTo(2);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.USABLE)).isEqualTo(1.5);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.ALLOCATED)).isEqualTo(1.75);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.OVERCOMMITTED)).isOne();

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(6));
      assertThat(brokerGauge(BrokerCpuMetricsDoc.ALLOCATED)).isEqualTo(1.5);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.OVERCOMMITTED)).isZero();
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(0));
      assertThat(brokerGauge(BrokerCpuMetricsDoc.ALLOCATED)).isZero();
    }
    assertThat(meterRegistry.getMeters()).isEmpty();
  }

  @Test
  void shouldAlertWhenFractionalContainerCapacityIsBelowRoundedJvmProcessors() {
    // given 1.5 CPUs from the container quota, which the JVM would report as 2 processors
    try (final var accounting =
        new PhysicalTenantCpuAccounting(
            LOCAL,
            Map.of(TENANT, SHARE),
            topologyWithReplicas(7),
            schedulers,
            sampler,
            meterRegistry,
            new ContainerCpuCapacity(150000, 100000),
            0)) {
      // when / then
      assertThat(brokerGauge(BrokerCpuMetricsDoc.CAPACITY)).isEqualTo(1.5);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.USABLE)).isEqualTo(1.5);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.ALLOCATED)).isEqualTo(1.75);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.OVERCOMMITTED)).isOne();
    }
  }

  @Test
  void shouldNotAlertWhenBudgetExactlyFitsAfterReserve(@TempDir final Path root)
      throws IOException {
    // given one third of a CPU with 10% reserved
    final var proc = Files.writeString(root.resolve("cgroup"), "0::/");
    Files.writeString(root.resolve("cpu.max"), "10000 30000");
    try (final var accounting =
        new PhysicalTenantCpuAccounting(
            LOCAL,
            Map.of(TENANT, 0.3),
            topologyWithReplicas(1),
            schedulers,
            sampler,
            meterRegistry,
            ContainerCpuCapacity.effectiveCapacity(1, proc, root),
            0.1)) {
      // then
      assertThat(brokerGauge(BrokerCpuMetricsDoc.USABLE)).isEqualTo(0.3);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.ALLOCATED)).isEqualTo(0.3);
      assertThat(brokerGauge(BrokerCpuMetricsDoc.OVERCOMMITTED)).isZero();

      // when / then
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(2));
      assertThat(brokerGauge(BrokerCpuMetricsDoc.OVERCOMMITTED)).isEqualTo(1);
    }
  }

  private double brokerGauge(final BrokerCpuMetricsDoc doc) {
    return meterRegistry.get(doc.getName()).gauge().value();
  }

  @ParameterizedTest
  @ValueSource(ints = {8, 9})
  void shouldWarnOnceWhenLocalBudgetExceedsWorkerCount(final int initialReplicas) {
    // given a pool at capacity or already over capacity on first registration
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger(PhysicalTenantCpuAccounting.class);
    recorder.start();
    logger.addAppender(recorder);
    try (final var accounting = accountingWithReplicas(initialReplicas)) {
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
      // when
      accounting.onPoolChanged(TENANT);

      // then
      assertThat(recorder.getAppendedEvents())
          .filteredOn(event -> event.getLevel() == Level.WARN)
          .hasSize(initialReplicas == 9 ? 1 : 0);
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(9));
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(9));
      assertThat(limitGauge()).isEqualTo(2.25);
      assertThat(recorder.getAppendedEvents())
          .filteredOn(event -> event.getLevel() == Level.WARN)
          .singleElement()
          .satisfies(
              event ->
                  assertThat(event.getMessage().getFormattedMessage())
                      .contains(TENANT, "2.25 cores", "2 worker threads"));
    } finally {
      logger.removeAppender(recorder);
      recorder.stop();
    }
  }

  @Test
  void shouldNotWarnWhenDecimalBudgetExactlyMatchesWorkerCount() {
    // given - 0.14 x 50 is 7.000000000000001 in binary floating point but exactly 7 in decimal
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger(PhysicalTenantCpuAccounting.class);
    recorder.start();
    logger.addAppender(recorder);
    final var exactPool = newPool(7);
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(exactPool));
    try (final var accounting = accounting(0.14, 50, 2, 0.25)) {
      // when
      accounting.onPoolChanged(TENANT);

      // then
      assertThat(limitGauge()).isEqualTo(7.0);
      assertThat(recorder.getAppendedEvents())
          .filteredOn(event -> event.getLevel() == Level.WARN)
          .isEmpty();
    } finally {
      logger.removeAppender(recorder);
      recorder.stop();
    }
  }

  @Test
  void shouldRegisterQuotaFromLocalReplicasAndReconcileOnTopologyChanges() {
    try (final var accounting = accountingWithReplicas(2)) {
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
      accounting.onPoolChanged(TENANT);
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(0));
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(1));

      final var published = publishedSnapshots(4);
      assertRegistration(published.get(0), pool, 0.5, 1);
      assertRegistration(published.get(1), pool, 0.75, 1);
      assertThat(published.get(2)).isEmpty();
      assertRegistration(published.get(3), pool, SHARE, 2);

      // Replica change keeps the same SampleRecorder; zero replicas replaces it on return
      assertThat(published.get(1).get(TENANT).sampleRecorder())
          .isSameAs(published.get(0).get(TENANT).sampleRecorder());
      assertThat(published.get(3).get(TENANT).sampleRecorder())
          .isNotSameAs(published.get(0).get(TENANT).sampleRecorder());
    }
  }

  @Test
  void shouldNotRegisterUntilPoolIsActiveAndUnregisterWhenReleased() {
    try (final var accounting = accountingWithReplicas(1)) {
      verifyNoInteractions(sampler);
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(2));

      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
      accounting.onPoolChanged(TENANT);
      when(schedulers.activePool(TENANT)).thenReturn(Optional.empty());
      accounting.onPoolChanged(TENANT);
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));

      final var published = publishedSnapshots(4);
      assertThat(published.get(0)).isEmpty();
      assertRegistration(published.get(1), pool, 0.5, 1);
      assertThat(published.get(2)).isEmpty();
      assertThat(published.get(3)).isEmpty();
    }
  }

  @Test
  void shouldOnlyPublishWhenTheCurrentPoolChanges() {
    // given
    final var replacement = newPool();
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
    try (final var accounting = accountingWithReplicas(1)) {
      accounting.onPoolChanged(TENANT);

      // when
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(replacement));
      accounting.onPoolChanged(TENANT);
      accounting.onPoolChanged(TENANT);

      // then
      final var published = publishedSnapshots(2);
      assertRegistration(published.get(0), pool, SHARE, 1);
      assertRegistration(published.get(1), replacement, SHARE, 2);
      verifyNoMoreInteractions(sampler);
    }
  }

  @Test
  void shouldRegisterMetersUpdateLimitAndRecordSamplesViaPublishedRecorder() {
    // given
    try (final var accounting = accountingWithReplicas(2)) {
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));

      // when - pool becomes active with 2 replicas
      accounting.onPoolChanged(TENANT);
      final var published = publishedSnapshots(1);
      final var recorder = published.getFirst().get(TENANT).sampleRecorder();
      recorder.record(
          Duration.ofMillis(150).toNanos(),
          Duration.ofMillis(100).toNanos(),
          Duration.ofMillis(100).toNanos(),
          true);

      // then - all metrics reflect the recorded sample and current budget limit
      assertThat(limitGauge()).isEqualTo(0.5);
      assertThat(counter(CpuBudgetMetricsDoc.USED)).isCloseTo(0.15, within(1e-9));
      assertThat(counter(CpuBudgetMetricsDoc.DEBT)).isCloseTo(0.10, within(1e-9));
      assertThat(counter(CpuBudgetMetricsDoc.BLOCKED)).isCloseTo(0.10, within(1e-9));
      assertThat(counter(CpuBudgetMetricsDoc.PERIODS)).isEqualTo(1.0);
      assertThat(counter(CpuBudgetMetricsDoc.BLOCKED_PERIODS)).isEqualTo(1.0);

      // when - topology changes replica count from 2 to 3
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));

      // then - limit updates without resetting counters
      assertThat(limitGauge()).isEqualTo(0.75);
      assertThat(counter(CpuBudgetMetricsDoc.USED)).isCloseTo(0.15, within(1e-9));
      assertThat(counter(CpuBudgetMetricsDoc.PERIODS)).isEqualTo(1.0);
    }

    // then - close removes all meters
    for (final var doc : CpuBudgetMetricsDoc.values()) {
      assertThat(meterRegistry.find(doc.getName()).meters()).isEmpty();
    }
  }

  @Test
  void shouldRemoveMetersWhenPoolReleasedOrHasZeroReplicasAndReRegisterOnReturn() {
    // given
    try (final var accounting = accountingWithReplicas(2)) {
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
      accounting.onPoolChanged(TENANT);
      assertThat(limitGauge()).isEqualTo(0.5);

      // when - replicas drop to zero
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(0));

      // then
      for (final var doc : CpuBudgetMetricsDoc.values()) {
        assertThat(meterRegistry.find(doc.getName()).meters()).isEmpty();
      }

      // when - replicas return
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(1));

      // then
      assertThat(limitGauge()).isEqualTo(SHARE);

      // when - pool is released
      when(schedulers.activePool(TENANT)).thenReturn(Optional.empty());
      accounting.onPoolChanged(TENANT);

      // then
      for (final var doc : CpuBudgetMetricsDoc.values()) {
        assertThat(meterRegistry.find(doc.getName()).meters()).isEmpty();
      }
    }
  }

  @Test
  void shouldRemoveAllMetersWhenUpdatesRaceWithClose() throws Exception {
    // given - pool and replica toggles run concurrently with each other and with close
    final var accounting = accountingWithReplicas(1);
    final var poolActive = new AtomicBoolean(true);
    when(schedulers.activePool(TENANT))
        .thenAnswer(ignored -> poolActive.get() ? Optional.of(pool) : Optional.empty());

    final var start = new CountDownLatch(1);
    final var stop = new AtomicBoolean();
    final var failures = new ConcurrentLinkedQueue<Throwable>();
    final var poolToggles = new AtomicInteger();
    final var replicaToggles = new AtomicInteger();
    final var threads =
        List.of(
            startWorker(
                start,
                stop,
                failures,
                poolToggles,
                () -> {
                  poolActive.set(!poolActive.get());
                  accounting.onPoolChanged(TENANT);
                }),
            startWorker(
                start,
                stop,
                failures,
                replicaToggles,
                () ->
                    accounting.onClusterConfigurationUpdated(
                        topologyWithReplicas(replicaToggles.get() % 2))));

    // when
    try {
      threads.forEach(Thread::start);
      start.countDown();
      awaitToggles(failures, poolToggles, replicaToggles, 200);
      accounting.close();
      awaitToggles(failures, poolToggles, replicaToggles, 400);
    } finally {
      stop.set(true);
      start.countDown();
      for (final var thread : threads) {
        thread.join(10_000);
      }
      accounting.close();
    }

    // then
    assertThat(failures).isEmpty();
    assertThat(meterRegistry.getMeters()).isEmpty();
  }

  private static Thread startWorker(
      final CountDownLatch start,
      final AtomicBoolean stop,
      final ConcurrentLinkedQueue<Throwable> failures,
      final AtomicInteger toggles,
      final Runnable action) {
    final var thread =
        new Thread(
            () -> {
              try {
                start.await();
                while (!stop.get()) {
                  action.run();
                  toggles.incrementAndGet();
                }
              } catch (final Throwable t) {
                failures.add(t);
              }
            },
            "cpu-accounting-worker");
    thread.setDaemon(true);
    return thread;
  }

  private static void awaitToggles(
      final Queue<Throwable> failures,
      final AtomicInteger first,
      final AtomicInteger second,
      final int expected) {
    final var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (first.get() < expected || second.get() < expected) {
      assertThat(failures).as("workers must keep running until the test stops them").isEmpty();
      assertThat(System.nanoTime()).as("workers made progress").isLessThan(deadline);
      Thread.onSpinWait();
    }
  }

  @Test
  void shouldExposeLatestSampleIncludingDebt() {
    try (final var accounting = accountingWithReplicas(1)) {
      final var usage = new CpuUsage(75_000_000, 25_000_000, 50_000_000);
      when(sampler.usage(TENANT)).thenReturn(Optional.of(usage));

      assertThat(accounting.usage(TENANT)).contains(usage);
    }
  }

  @Test
  void shouldCloseSamplerAndIgnoreLateNotifications() {
    // given
    final var accounting = accountingWithReplicas(1);
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
    accounting.onPoolChanged(TENANT);
    assertRegistration(publishedSnapshots(1).getFirst(), pool, SHARE, 1);

    final var latePool = newPool();

    // when
    accounting.close();
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(latePool));
    accounting.onPoolChanged(TENANT);
    accounting.onClusterConfigurationUpdated(topologyWithReplicas(2));

    // then
    verify(sampler).close();
    verifyNoMoreInteractions(sampler);
    assertThat(meterRegistry.getMeters()).isEmpty();
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Registration>> publishedSnapshots(final int expectedCalls) {
    final ArgumentCaptor<Map<String, Registration>> captor = ArgumentCaptor.forClass(Map.class);
    verify(sampler, times(expectedCalls)).publishRegistrations(captor.capture());
    return captor.getAllValues();
  }

  private static void assertRegistration(
      final Map<String, Registration> registrations,
      final TenantScheduler expectedPool,
      final double expectedQuota,
      final long expectedGeneration) {
    assertThat(registrations).containsOnlyKeys(TENANT);
    final var actual = registrations.get(TENANT);
    assertThat(actual.target().group()).isSameAs(expectedPool.threadGroup());
    assertThat(actual.cpus()).isEqualTo(expectedQuota);
    assertThat(actual.target().generation()).isEqualTo(expectedGeneration);
    assertThat(actual.target().gate()).isSameAs(expectedPool.scheduler().cpuBudgetGate());
  }

  private double limitGauge() {
    return meterRegistry
        .get(CpuBudgetMetricsDoc.LIMIT.getName())
        .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), TENANT)
        .gauge()
        .value();
  }

  private double counter(final CpuBudgetMetricsDoc doc) {
    return meterRegistry
        .get(doc.getName())
        .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), TENANT)
        .functionCounter()
        .count();
  }

  private static TenantScheduler newPool() {
    return newPool(2);
  }

  private static TenantScheduler newPool(final int workerCount) {
    final var scheduler = mock(ActorScheduler.class);
    final var gate = new CpuBudgetGate();
    when(scheduler.cpuBudgetGate()).thenReturn(gate);
    return new TenantScheduler(scheduler, new ThreadGroup(TENANT), workerCount);
  }

  private PhysicalTenantCpuAccounting accountingWithReplicas(final int replicas) {
    return accounting(SHARE, replicas, 2, 0.25);
  }

  private PhysicalTenantCpuAccounting accounting(
      final double share, final int replicas, final int processors, final double reservedFraction) {
    return new PhysicalTenantCpuAccounting(
        LOCAL,
        Map.of(TENANT, share),
        topologyWithReplicas(replicas),
        schedulers,
        sampler,
        meterRegistry,
        processors,
        reservedFraction);
  }

  private static CurrentClusterConfiguration topologyWithReplicas(final int localReplicas) {
    final var partition = PartitionState.joining(1, DynamicPartitionConfig.init());
    final var local =
        IntStream.rangeClosed(1, localReplicas)
            .boxed()
            .collect(Collectors.toMap(id -> id, id -> partition));
    return CurrentClusterConfiguration.init()
        .initPartitionGroup(TENANT)
        .updatePartitionGroupConfig(
            TENANT,
            group ->
                group
                    .addMember(LOCAL, BrokerPartitionState.initialize(local))
                    .addMember(REMOTE, BrokerPartitionState.initialize(Map.of(1, partition))));
  }
}
