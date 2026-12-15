/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
}
