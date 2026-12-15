/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class TenantAwareActivateJobsHandlerTest {

  private ActorScheduler sharedScheduler;
  private ActorScheduler tenantAScheduler;
  private ActorScheduler tenantBScheduler;
  private ThreadGroup tenantAGroup;
  private ThreadGroup tenantBGroup;

  @BeforeEach
  void setUp() {
    sharedScheduler = newScheduler("shared", "gateway-", Thread.currentThread().getThreadGroup());
    tenantAGroup = new ThreadGroup("gateway-tenanta");
    tenantBGroup = new ThreadGroup("gateway-tenantb");
    tenantAScheduler = newScheduler("tenanta", "gateway-tenanta-", tenantAGroup);
    tenantBScheduler = newScheduler("tenantb", "gateway-tenantb-", tenantBGroup);
    sharedScheduler.start();
    tenantAScheduler.start();
    tenantBScheduler.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    tenantAScheduler.close();
    tenantBScheduler.close();
    sharedScheduler.close();
  }

  @Test
  void shouldRouteEachTenantToItsDedicatedSchedulerAndFallbackToShared() throws Exception {
    // given
    final var sharedThread = new CompletableFuture<Thread>();
    final var tenantAThread = new CompletableFuture<Thread>();
    final var tenantBThread = new CompletableFuture<Thread>();
    final Map<String, ActorSchedulingService> tenantSchedulers =
        Map.of("tenanta", tenantAScheduler, "tenantb", tenantBScheduler);

    try (final var sut =
        new TenantAwareActivateJobsHandler<String>(
            new RecordingHandler(sharedThread),
            tenantId ->
                new RecordingHandler("tenanta".equals(tenantId) ? tenantAThread : tenantBThread),
            "ActivateJobsHandler",
            tenantId -> Optional.ofNullable(tenantSchedulers.get(tenantId)))) {
      final var started = new CompletableFuture<Void>();
      sharedScheduler.submitActor(
          Actor.newActor()
              .name("ActivateJobsHandler")
              .actorStartedHandler(sut.andThen(ignored -> started.complete(null)))
              .build());
      started.get(10, TimeUnit.SECONDS);

      // when
      sut.activateJobs(requestFor("tenanta"), mockObserver(), r -> {}, 1_000);
      sut.activateJobs(requestFor("tenantb"), mockObserver(), r -> {}, 1_000);
      sut.activateJobs(requestFor("tenantc"), mockObserver(), r -> {}, 1_000);

      // then
      final var aThread = tenantAThread.get(10, TimeUnit.SECONDS);
      final var bThread = tenantBThread.get(10, TimeUnit.SECONDS);
      final var sThread = sharedThread.get(10, TimeUnit.SECONDS);

      assertThat(aThread.getThreadGroup()).isSameAs(tenantAGroup);
      assertThat(aThread.getName()).startsWith("gateway-tenanta-");
      assertThat(bThread.getThreadGroup()).isSameAs(tenantBGroup);
      assertThat(bThread.getName()).startsWith("gateway-tenantb-");
      assertThat(sThread.getThreadGroup()).isNotSameAs(tenantAGroup).isNotSameAs(tenantBGroup);
      assertThat(sThread.getName()).startsWith("gateway-zb-actors-");
    }
  }

  @SuppressWarnings("unchecked")
  private static ResponseObserver<String> mockObserver() {
    return mock(ResponseObserver.class);
  }

  private static BrokerActivateJobsRequest requestFor(final String physicalTenantId) {
    final var request = new BrokerActivateJobsRequest("test-job").setMaxJobsToActivate(1);
    request.setPartitionGroup(physicalTenantId);
    return request;
  }

  private static ActorScheduler newScheduler(
      final String name, final String prefix, final ThreadGroup group) {
    return ActorScheduler.newActorScheduler()
        .setSchedulerName(name)
        .setCpuBoundActorThreadCount(1)
        .setIoBoundActorThreadCount(0)
        .setActorThreadFactory(new DefaultActorThreadFactory(prefix, group))
        .build();
  }

  private static final class RecordingHandler implements ActivateJobsHandler<String> {
    private final CompletableFuture<Thread> executionThread;
    private ActorControl actor;

    private RecordingHandler(final CompletableFuture<Thread> executionThread) {
      this.executionThread = executionThread;
    }

    @Override
    public void accept(final ActorControl actor) {
      this.actor = actor;
    }

    @Override
    public void activateJobs(
        final BrokerActivateJobsRequest request,
        final ResponseObserver<String> responseObserver,
        final Consumer<Runnable> setCancelHandler,
        final long requestTimeout) {
      actor.run(() -> executionThread.complete(Thread.currentThread()));
    }
  }
}
