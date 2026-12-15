/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.scheduler.ActorMetricsDoc.ActorMetricsKeyName;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class TenantActorRegistryTest {

  private ActorScheduler tenantBScheduler;

  @BeforeEach
  void setUp() {
    tenantBScheduler =
        ActorScheduler.newActorScheduler()
            .setSchedulerName("tenantb")
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .build();
    tenantBScheduler.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    tenantBScheduler.close();
  }

  @Test
  void shouldNotBlockOtherTenantsOrCloseWhenOneTenantStartupNeverCompletes() throws Exception {
    // given - tenant A's scheduler returns a submission future that never completes (simulating
    // a submission racing with scheduler shutdown), while tenant B has a healthy scheduler.
    final var tenantASubmitted = new CountDownLatch(1);
    final ActorSchedulingService stalledScheduler =
        new ActorSchedulingService() {
          @Override
          public ActorFuture<Void> submitActor(final Actor actor) {
            tenantASubmitted.countDown();
            return new CompletableActorFuture<>();
          }

          @Override
          public ActorFuture<Void> submitActor(
              final Actor actor, final SchedulingHints schedulingHints) {
            return submitActor(actor);
          }
        };
    final Map<String, ActorSchedulingService> schedulers =
        Map.of("tenanta", stalledScheduler, "tenantb", tenantBScheduler);

    final var startupTimeout = Duration.ofMillis(300);
    final var tenantBActorControl = new AtomicReference<ActorControl>();
    final var registry =
        TenantActorRegistry.<Consumer<ActorControl>>forHandlers(
            tenantId -> Optional.ofNullable(schedulers.get(tenantId)),
            "TestHandler",
            tenantId ->
                actorControl -> {
                  if ("tenantb".equals(tenantId)) {
                    tenantBActorControl.set(actorControl);
                  }
                },
            ignored -> {},
            startupTimeout);

    // when - start tenant A on a background thread so it blocks awaiting startup
    final var tenantAResult = CompletableFuture.supplyAsync(() -> registry.getOrCreate("tenanta"));
    assertThat(tenantASubmitted.await(5, TimeUnit.SECONDS)).isTrue();

    // then - tenant B can still be created immediately without waiting for tenant A
    final var tenantBHandler = registry.getOrCreate("tenantb");
    assertThat(tenantBHandler).isNotNull();
    assertThat(tenantBActorControl.get()).isNotNull();

    // and - closing the registry completes promptly without waiting for tenant A
    final var closeFuture = CompletableFuture.runAsync(registry::close);
    closeFuture.get(5, TimeUnit.SECONDS);

    // and - tenant A times out cleanly and falls back (returns null) instead of hanging forever
    assertThat(tenantAResult.get(5, TimeUnit.SECONDS)).isNull();
  }

  @Test
  void shouldDiscardStaleGenerationCreationInsteadOfReplacingNewerEntry() throws Exception {
    // given - two healthy scheduler generations for tenant A
    final var gen1 =
        ActorScheduler.newActorScheduler()
            .setSchedulerName("tenanta-gen1")
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .build();
    final var gen2 =
        ActorScheduler.newActorScheduler()
            .setSchedulerName("tenanta-gen2")
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .build();
    gen1.start();
    gen2.start();

    try {
      final var currentScheduler = new AtomicReference<ActorSchedulingService>(gen1);
      final var gen1EnteredFactory = new CountDownLatch(1);
      final var allowGen1ToFinish = new CountDownLatch(1);
      final var creationSeq = new AtomicInteger();
      final var gen1Closed = new CountDownLatch(1);
      final var gen2Closed = new CountDownLatch(1);

      record TestHandler(int id) implements Consumer<ActorControl> {
        @Override
        public void accept(final ActorControl actorControl) {}
      }

      final var registry =
          TenantActorRegistry.<TestHandler>forHandlers(
              tenantId ->
                  "tenanta".equals(tenantId)
                      ? Optional.ofNullable(currentScheduler.get())
                      : Optional.empty(),
              "TestHandler",
              tenantId -> {
                final int id = creationSeq.incrementAndGet();
                if (id == 1) {
                  gen1EnteredFactory.countDown();
                  try {
                    assertThat(allowGen1ToFinish.await(5, TimeUnit.SECONDS)).isTrue();
                  } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
                return new TestHandler(id);
              },
              handler -> {
                if (handler.id() == 1) {
                  gen1Closed.countDown();
                } else if (handler.id() == 2) {
                  gen2Closed.countDown();
                }
              });

      // when - thread 1 starts creating handler 1 on gen1 and pauses before publication
      final var gen1Result = CompletableFuture.supplyAsync(() -> registry.getOrCreate("tenanta"));
      assertThat(gen1EnteredFactory.await(5, TimeUnit.SECONDS)).isTrue();

      // and - scheduler moves to gen2 and thread 2 installs handler 2
      currentScheduler.set(gen2);
      final var gen2Handler = registry.getOrCreate("tenanta");
      assertThat(gen2Handler).isNotNull();
      assertThat(gen2Handler.id()).isEqualTo(2);

      // and - thread 1 resumes and attempts to publish its stale gen1 creation
      allowGen1ToFinish.countDown();
      final var returnedToGen1Caller = gen1Result.get(5, TimeUnit.SECONDS);

      // then - stale handler 1 is discarded and closed, while handler 2 stays active and open
      assertThat(gen1Closed.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(gen2Closed.getCount()).isEqualTo(1);
      assertThat(registry.getActive("tenanta")).isSameAs(gen2Handler);
      assertThat(returnedToGen1Caller).isSameAs(gen2Handler);

      registry.close();
      assertThat(gen2Closed.await(5, TimeUnit.SECONDS)).isTrue();
    } finally {
      gen1.close();
      gen2.close();
    }
  }

  @Test
  void shouldCoalesceConcurrentFirstRequestsAndKeepSurvivingActorMetersRegistered()
      throws Exception {
    // given - scheduler with actor metrics enabled
    final var meterRegistry = new SimpleMeterRegistry();
    final var meteredScheduler =
        ActorScheduler.newActorScheduler()
            .setSchedulerName("tenanta-metered")
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .setMeterRegistry(meterRegistry)
            .build();
    meteredScheduler.start();

    try {
      final var creationCount = new AtomicInteger();
      final var firstEnteredFactory = new CountDownLatch(1);
      final var allowFirstToFinish = new CountDownLatch(1);

      final var registry =
          TenantActorRegistry.<Consumer<ActorControl>>forHandlers(
              tenantId ->
                  "tenanta".equals(tenantId) ? Optional.of(meteredScheduler) : Optional.empty(),
              "MeteredHandler",
              tenantId -> {
                if (creationCount.incrementAndGet() == 1) {
                  firstEnteredFactory.countDown();
                  try {
                    assertThat(allowFirstToFinish.await(5, TimeUnit.SECONDS)).isTrue();
                  } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
                return ignored -> {};
              },
              ignored -> {});

      // when - multiple concurrent first requests arrive for the same tenant and scheduler
      final int concurrency = 4;
      final List<CompletableFuture<Consumer<ActorControl>>> callers = new ArrayList<>();
      callers.add(CompletableFuture.supplyAsync(() -> registry.getOrCreate("tenanta")));
      assertThat(firstEnteredFactory.await(5, TimeUnit.SECONDS)).isTrue();
      for (int i = 1; i < concurrency; i++) {
        callers.add(CompletableFuture.supplyAsync(() -> registry.getOrCreate("tenanta")));
      }
      allowFirstToFinish.countDown();

      final var results = new ArrayList<Consumer<ActorControl>>(concurrency);
      for (final var caller : callers) {
        results.add(caller.get(5, TimeUnit.SECONDS));
      }

      // then - only one actor was created, all callers received the same handler, and its meters
      // remain registered (no losing duplicate actor closed and removed shared meter IDs)
      assertThat(creationCount.get()).isEqualTo(1);
      assertThat(results).allSatisfy(handler -> assertThat(handler).isSameAs(results.getFirst()));
      assertThat(
              meterRegistry
                  .find(ActorMetricsDoc.EXECUTION_COUNT.getName())
                  .tag(ActorMetricsKeyName.ACTOR_NAME.asString(), "MeteredHandler-tenanta")
                  .counter())
          .isNotNull();
      assertThat(
              meterRegistry
                  .find(ActorMetricsDoc.JOB_QUEUE_LENGTH.getName())
                  .tag(ActorMetricsKeyName.ACTOR_NAME.asString(), "MeteredHandler-tenanta")
                  .gauge())
          .isNotNull();

      registry.close();
    } finally {
      meteredScheduler.close();
    }
  }

  @Test
  void shouldEvictRetiredActorEntryWithoutSubsequentLookupAndPreserveReplacement()
      throws Exception {
    // given - two scheduler generations for tenant A
    final var gen1 =
        ActorScheduler.newActorScheduler()
            .setSchedulerName("tenanta-evict-gen1")
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .build();
    final var gen2 =
        ActorScheduler.newActorScheduler()
            .setSchedulerName("tenanta-evict-gen2")
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .build();
    gen1.start();
    gen2.start();

    try {
      final var currentScheduler = new AtomicReference<ActorSchedulingService>(gen1);
      final var registry =
          TenantActorRegistry.forActors(
              tenantId ->
                  "tenanta".equals(tenantId)
                      ? Optional.ofNullable(currentScheduler.get())
                      : Optional.empty(),
              tenantId -> new Actor("Evictable-" + tenantId) {});

      // when - tenant A actor is created and then retired without any further registry lookups
      final var firstActor = registry.getOrCreate("tenanta");
      assertThat(firstActor).isNotNull();
      assertThat(registry.entryCount()).isEqualTo(1);

      currentScheduler.set(null);
      firstActor.closeAsync().join(5, TimeUnit.SECONDS);

      // then - entry is evicted automatically on actor closure without calling
      // getOrCreate/getActive
      Awaitility.await("retired tenant entry evicted")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(registry.entryCount()).isZero());

      // and - when a replacement generation is installed before the old actor finishes closing,
      // the old actor's retirement must not evict its replacement
      currentScheduler.set(gen1);
      final var oldActor = registry.getOrCreate("tenanta");
      assertThat(oldActor).isNotNull();

      currentScheduler.set(gen2);
      final var newActor = registry.getOrCreate("tenanta");
      assertThat(newActor).isNotNull().isNotSameAs(oldActor);

      // wait for old actor to finish closing (closed asynchronously during replacement)
      oldActor.closeAsync().join(5, TimeUnit.SECONDS);
      assertThat(registry.entryCount()).isEqualTo(1);
      assertThat(registry.getActive("tenanta")).isSameAs(newActor);

      registry.close();
    } finally {
      gen1.close();
      gen2.close();
    }
  }
}
