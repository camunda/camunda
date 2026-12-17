/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.exporter.context.ExporterContext;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.PoolListener;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.exporter.test.ExporterTestConfiguration;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

final class PhysicalTenantActorSchedulersTest {

  private final List<ActorScheduler> created = new CopyOnWriteArrayList<>();
  private final List<String> factoryCalls = new CopyOnWriteArrayList<>();
  private ActorScheduler sharedScheduler;

  @BeforeEach
  void setUp() {
    sharedScheduler = newScheduler("shared", "shared-");
    created.clear();
    sharedScheduler.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    sharedScheduler.close();
    for (final var scheduler : new ArrayList<>(created)) {
      try {
        scheduler.close();
      } catch (final Exception ignored) {
        // already stopped
      }
    }
  }

  @Test
  void shouldNotCreateSchedulerBeforeAnActorIsSubmitted() {
    // given
    final var sut = dedicatedSchedulers();

    // when
    sut.schedulingService("tenanta");

    // then
    assertThat(factoryCalls).isEmpty();
  }

  @Test
  void shouldCreateBudgetedExporterExecutorAfterTheTenantPoolStarts() throws Exception {
    final var sut = dedicatedSchedulers();
    final var tenant = "tenanta";
    try (final var context = exporterContext(sut, tenant)) {
      assertThat(factoryCalls).isEmpty();
      threadNameOf(sut.schedulingService(tenant), SchedulingHints.cpuBound());
      final var pool = sut.activePool(tenant).orElseThrow();
      final var gate = pool.scheduler().cpuBudgetGate();
      try (final var executor = context.createScheduledExecutor(1, null, null)) {
        gate.setExhausted(true);
        try {
          final var task = executor.submit(() -> Thread.currentThread().getThreadGroup());
          assertThatThrownBy(() -> task.get(100, TimeUnit.MILLISECONDS))
              .isInstanceOf(TimeoutException.class);
          gate.setExhausted(false);
          assertThat(task.get(5, TimeUnit.SECONDS)).isSameAs(pool.threadGroup());
        } finally {
          gate.setExhausted(false);
        }
      }
    }
  }

  @Test
  void shouldFailToCreateExporterExecutorWithoutAnActiveTenantPool() {
    final var sut = dedicatedSchedulers();
    final var factory = sut.scheduledExecutorFactory("tenanta");

    assertThatThrownBy(() -> factory.create(1, null, null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("tenanta");
  }

  @Test
  void shouldCreateUngatedExporterExecutorWhenSharingTheScheduler() throws Exception {
    final var sut = PhysicalTenantActorSchedulers.shared(sharedScheduler);
    try (final var context = exporterContext(sut, "tenanta");
        final var executor =
            context.createScheduledExecutor(
                1, Thread.ofPlatform().name("shared-background-", 0).factory(), null)) {
      assertThat(executor).isExactlyInstanceOf(ScheduledThreadPoolExecutor.class);
      assertThat(executor.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS))
          .isEqualTo("shared-background-0");
    }
  }

  @Test
  void shouldRunActorsOnThreadsOfTheTenant() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    final var service = sut.schedulingService("tenanta");

    // when
    final var cpuThread = threadNameOf(service, SchedulingHints.cpuBound());
    final var ioThread = threadNameOf(service, SchedulingHints.ioBound());

    // then
    assertThat(cpuThread).isEqualTo("tenanta-zb-actors-0");
    assertThat(ioThread).isEqualTo("tenanta-zb-fs-workers-0");
    assertThat(threadNameOf(sharedScheduler, SchedulingHints.cpuBound()))
        .doesNotStartWith("tenanta");
  }

  @Test
  void shouldRunActorsOfDifferentTenantsOnDifferentSchedulers() throws Exception {
    // given
    final var sut = dedicatedSchedulers();

    // when
    final var threadOfA =
        threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    final var threadOfB =
        threadNameOf(sut.schedulingService("tenantb"), SchedulingHints.cpuBound());

    // then
    assertThat(threadOfA).startsWith("tenanta-");
    assertThat(threadOfB).startsWith("tenantb-");
    assertThat(factoryCalls).containsExactlyInAnyOrder("tenanta", "tenantb");
  }

  @Test
  void shouldReuseSchedulerOfTenantForFurtherActors() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    final var service = sut.schedulingService("tenanta");

    // when
    threadNameOf(service, SchedulingHints.cpuBound());
    threadNameOf(service, SchedulingHints.ioBound());
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());

    // then
    assertThat(factoryCalls).containsExactly("tenanta");
  }

  @Test
  void shouldSubmitToAnExistingPoolWhileAnotherPoolIsBeingCreated() throws Exception {
    // given
    final var factoryStarted = new CompletableFuture<Void>();
    final var resumeFactory = new CompletableFuture<Void>();
    final var sut =
        PhysicalTenantActorSchedulers.dedicated(
            id -> {
              if ("starting-pool".equals(id)) {
                factoryStarted.complete(null);
                resumeFactory.join();
              }
              final var group = new ThreadGroup(id);
              return new TenantScheduler(newScheduler(id, id + "-", group), group, 2);
            });
    final var runningPool = sut.schedulingService("running-pool");
    threadNameOf(runningPool, SchedulingHints.cpuBound());

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      // when
      final var creating =
          executor.submit(
              () ->
                  threadNameOf(sut.schedulingService("starting-pool"), SchedulingHints.cpuBound()));
      try {
        factoryStarted.get(10, TimeUnit.SECONDS);

        // then
        final var submission =
            executor.submit(() -> threadNameOf(runningPool, SchedulingHints.cpuBound()));
        assertThat(submission.get(10, TimeUnit.SECONDS)).isEqualTo("running-pool-zb-actors-0");
      } finally {
        resumeFactory.complete(null);
      }
      assertThat(creating.get(10, TimeUnit.SECONDS)).isEqualTo("starting-pool-zb-actors-0");
    }
  }

  @Test
  void shouldStopSchedulerOfTenantOnRelease() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    final var scheduler = created.get(0);

    // when
    final var released = sut.release("tenanta");

    // then
    assertThat(released).succeedsWithin(Duration.ofSeconds(10));
    assertThatThrownBy(() -> scheduler.submitActor(new Actor() {}))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldCompleteReleaseWhenSchedulerFailsToStop() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    // stopping a scheduler that is not running fails
    created.get(0).stop().get(10, TimeUnit.SECONDS);

    // when
    final var released = sut.release("tenanta");

    // then
    assertThat(released).succeedsWithin(Duration.ofSeconds(10));
  }

  @Test
  void shouldCreateNewSchedulerWhenTenantIsUsedAfterRelease() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    assertThat(sut.release("tenanta")).succeedsWithin(Duration.ofSeconds(10));

    // when
    final var thread = threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());

    // then
    assertThat(thread).isEqualTo("tenanta-zb-actors-0");
    assertThat(factoryCalls).containsExactly("tenanta", "tenanta");
  }

  @Test
  void shouldNotAffectOtherTenantsOnRelease() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    threadNameOf(sut.schedulingService("tenantb"), SchedulingHints.cpuBound());

    // when
    assertThat(sut.release("tenanta")).succeedsWithin(Duration.ofSeconds(10));

    // then
    assertThat(threadNameOf(sut.schedulingService("tenantb"), SchedulingHints.cpuBound()))
        .isEqualTo("tenantb-zb-actors-0");
    assertThat(factoryCalls).containsExactly("tenanta", "tenantb");
  }

  @Test
  void shouldCompleteReleaseOfTenantWithoutScheduler() {
    // given
    final var sut = dedicatedSchedulers();

    // when
    final var released = sut.release("unknown");

    // then
    assertThat(released).succeedsWithin(Duration.ofSeconds(1));
  }

  @Test
  void shouldStopAllSchedulersOnClose() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    threadNameOf(sut.schedulingService("tenantb"), SchedulingHints.cpuBound());

    // when
    sut.close();

    // then
    assertThat(created).hasSize(2);
    for (final var scheduler : created) {
      assertThatThrownBy(() -> scheduler.submitActor(new Actor() {}))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void shouldRejectDedicatedSubmissionsWhileClosing() throws Exception {
    // given
    final var sut = dedicatedSchedulers();
    final var firstId = "closing-first";
    final var secondId = "closing-second";
    threadNameOf(sut.schedulingService(firstId), SchedulingHints.cpuBound());
    threadNameOf(sut.schedulingService(secondId), SchedulingHints.cpuBound());
    final var releaseStarted = new CompletableFuture<String>();
    final var resumeRelease = new CompletableFuture<Void>();
    sut.setPoolListener(
        id -> {
          if (sut.threadGroupOf(id).isEmpty()) {
            releaseStarted.complete(id);
            resumeRelease.join();
          }
        });

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      // when
      final var shutdown = executor.submit(sut::close);
      try {
        final var removedId = releaseStarted.get(10, TimeUnit.SECONDS);
        final var stillRegisteredId = removedId.equals(firstId) ? secondId : firstId;

        // then
        assertThat(sut.threadGroupOf(stillRegisteredId)).isPresent();
        assertThatThrownBy(
                () -> sut.schedulingService(stillRegisteredId).submitActor(new Actor() {}))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> sut.schedulingService(removedId).submitActor(new Actor() {}))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        resumeRelease.complete(null);
      }
      shutdown.get(10, TimeUnit.SECONDS);
    }
    assertThat(factoryCalls).containsExactly(firstId, secondId);
  }

  @Test
  void shouldRejectPoolCreationWhenCloseWinsTheLifecycleLock() {
    // given
    final var tenantId = "close-before-creation";
    try (final var sut = dedicatedSchedulers()) {
      final var service = sut.schedulingService(tenantId);
      final var actor = new Actor() {};
      final var submission = new FutureTask<>(() -> service.submitActor(actor));
      final var threads = ManagementFactory.getThreadMXBean();
      final long lockOwnerId = Thread.currentThread().threadId();

      // when
      synchronized (sut) {
        final var submitter = Thread.ofPlatform().daemon().start(submission);
        await()
            .atMost(Duration.ofSeconds(10))
            .until(
                () -> {
                  final var info = threads.getThreadInfo(submitter.threadId());
                  return info != null && info.getLockOwnerId() == lockOwnerId;
                });
        sut.close();
      }

      // then
      assertThatThrownBy(() -> submission.get(10, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThat(factoryCalls).isEmpty();
      assertThat(sut.threadGroupOf(tenantId)).isEmpty();
    }
  }

  @Test
  void shouldRunActorsOnSharedSchedulerWhenNotDedicated() throws Exception {
    // given
    final var sut = PhysicalTenantActorSchedulers.shared(sharedScheduler);

    // when
    final var thread = threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());

    // then
    assertThat(thread).isEqualTo("shared-zb-actors-0");
    assertThat(sut.schedulingService("tenantb")).isSameAs(sharedScheduler);
  }

  @Test
  void shouldNotStopSharedSchedulerOnReleaseOrClose() throws Exception {
    // given
    final var sut = PhysicalTenantActorSchedulers.shared(sharedScheduler);

    // when
    assertThat(sut.release("tenanta")).succeedsWithin(Duration.ofSeconds(1));
    sut.close();

    // then
    assertThat(threadNameOf(sharedScheduler, SchedulingHints.cpuBound()))
        .isEqualTo("shared-zb-actors-0");
  }

  @Test
  void shouldNotifyListenerOutsideLifecycleLockForCreationAndRelease() throws Exception {
    final var sut = dedicatedSchedulers();
    final List<Optional<ThreadGroup>> observedGroups = new ArrayList<>();
    sut.setPoolListener(
        id -> {
          assertThat(Thread.holdsLock(sut)).isFalse();
          observedGroups.add(sut.threadGroupOf(id));
        });
    assertThat(sut.threadGroupOf("tenanta")).isEmpty();

    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    final var group = sut.threadGroupOf("tenanta").orElseThrow();

    assertThat(sut.release("tenanta")).succeedsWithin(Duration.ofSeconds(1));
    assertThat(observedGroups).containsExactly(Optional.of(group), Optional.empty());
    assertThat(sut.threadGroupOf("tenanta")).isEmpty();
  }

  @Test
  void shouldAllowAnotherTenantToSubmitWhilePoolListenerIsBlocked() throws Exception {
    final var sut = dedicatedSchedulers();
    final var otherTenant = sut.schedulingService("tenantb");
    threadNameOf(otherTenant, SchedulingHints.cpuBound());
    final var notificationStarted = new CompletableFuture<Void>();
    final var resumeNotification = new CompletableFuture<Void>();
    sut.setPoolListener(
        id -> {
          if ("tenanta".equals(id)) {
            notificationStarted.complete(null);
            resumeNotification.join();
          }
        });

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var first =
          executor.submit(
              () -> threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound()));
      try {
        assertThat(notificationStarted).succeedsWithin(Duration.ofSeconds(10));

        // The slow listener models a baseline CPU read for a newly created pool. Work on
        // an existing pool must not wait for that read.
        final var second =
            executor.submit(() -> threadNameOf(otherTenant, SchedulingHints.cpuBound()));
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo("tenantb-zb-actors-0");
        assertThat(first.isDone()).isFalse();
      } finally {
        resumeNotification.complete(null);
      }
      assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo("tenanta-zb-actors-0");
    }
  }

  @Test
  void shouldDeliverReplayAndAllowLifecycleChangesWhenListenerThrows() throws Exception {
    final var sut = dedicatedSchedulers();
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    threadNameOf(sut.schedulingService("tenantb"), SchedulingHints.cpuBound());
    final var notifications = new ArrayList<String>();
    final PoolListener listener =
        id -> {
          assertThat(Thread.holdsLock(sut)).isFalse();
          notifications.add(id);
          throw new IllegalStateException("Listener failed");
        };

    sut.setPoolListener(listener);
    assertThat(notifications).containsExactlyInAnyOrder("tenanta", "tenantb");
    notifications.clear();

    assertThat(sut.release("tenanta")).succeedsWithin(Duration.ofSeconds(1));
    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    assertThat(notifications).containsExactly("tenanta", "tenanta");

    sut.clearPoolListener(listener);
    sut.close();
    assertThat(notifications).hasSize(2);
  }

  @Test
  void shouldNotNotifyListenerForSharedPool() throws Exception {
    final var sut = PhysicalTenantActorSchedulers.shared(sharedScheduler);
    final var listener = mock(PoolListener.class);
    sut.setPoolListener(listener);

    threadNameOf(sut.schedulingService("tenanta"), SchedulingHints.cpuBound());
    sut.release("tenanta");

    assertThat(sut.threadGroupOf("tenanta")).isEmpty();
    verifyNoInteractions(listener);
  }

  private PhysicalTenantActorSchedulers dedicatedSchedulers() {
    return PhysicalTenantActorSchedulers.dedicated(
        tenantId -> {
          factoryCalls.add(tenantId);
          final var group = new ThreadGroup(tenantId);
          return new TenantScheduler(newScheduler(tenantId, tenantId + "-", group), group, 2);
        });
  }

  private static ExporterContext exporterContext(
      final PhysicalTenantActorSchedulers schedulers, final String tenantId) {
    return new ExporterContext(
        LoggerFactory.getLogger(PhysicalTenantActorSchedulersTest.class),
        new ExporterTestConfiguration<>("test", Map.of()),
        new PartitionId(tenantId, 1),
        "",
        null,
        new SimpleMeterRegistry(),
        InstantSource.system(),
        schedulers.scheduledExecutorFactory(tenantId));
  }

  private ActorScheduler newScheduler(final String name, final String threadPrefix) {
    return newScheduler(name, threadPrefix, Thread.currentThread().getThreadGroup());
  }

  private ActorScheduler newScheduler(
      final String name, final String threadPrefix, final ThreadGroup group) {
    final var scheduler =
        ActorScheduler.newActorScheduler()
            .setSchedulerName(name)
            .setActorThreadFactory(new DefaultActorThreadFactory(threadPrefix, group))
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(1)
            .build();
    created.add(scheduler);
    return scheduler;
  }

  private static String threadNameOf(
      final ActorSchedulingService scheduler, final SchedulingHints hints) throws Exception {
    final var name = new CompletableFuture<String>();
    scheduler.submitActor(
        new Actor() {
          @Override
          protected void onActorStarted() {
            name.complete(Thread.currentThread().getName());
          }
        },
        hints);
    return name.get(10, TimeUnit.SECONDS);
  }
}
