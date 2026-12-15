/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerResponseConsumer;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.dto.BrokerRequest;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.gateway.api.util.StubbedBrokerClient;
import io.camunda.zeebe.gateway.api.util.StubbedTopologyManager;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateProbesRequest;
import io.camunda.zeebe.gateway.impl.configuration.LongPollingCfg;
import io.camunda.zeebe.gateway.impl.probe.LongPollingActivateProbesHandler;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsFactory;
import io.camunda.zeebe.protocol.impl.record.value.job.JobBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeBatchRecord;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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

  @Test
  void shouldNotAccumulateSubscriptionsOnRepeatedTenantRecreationAndPreserveIndependentSubscribers()
      throws Exception {
    // given - two independent handlers (gRPC and REST) sharing one broker client
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    final var returnJobs = new AtomicBoolean(false);
    final var pollThreads = new CopyOnWriteArrayList<Thread>();
    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        request -> {
          pollThreads.add(Thread.currentThread());
          final var batch = new JobBatchRecord();
          if (returnJobs.get()) {
            batch.jobs().add().setType("test-job").setWorker("worker");
          }
          return new BrokerResponse<>(batch, 1, 1L);
        });

    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>();
    final List<ActorScheduler> createdSchedulers = new ArrayList<>();
    try (final var grpcHandler =
            newLongPollingTenantAwareHandler(
                brokerClient,
                LongPollingMetricsDoc.GatewayProtocol.GRPC,
                tenantId ->
                    "tenanta".equals(tenantId)
                        ? Optional.ofNullable(currentTenantAScheduler.get())
                        : Optional.empty());
        final var restHandler =
            newLongPollingTenantAwareHandler(
                brokerClient,
                LongPollingMetricsDoc.GatewayProtocol.REST,
                tenantId ->
                    "tenanta".equals(tenantId)
                        ? Optional.ofNullable(currentTenantAScheduler.get())
                        : Optional.empty())) {
      startOnShared("ActivateJobsHandlerGrpc", grpcHandler);
      startOnShared("ActivateJobsHandlerRest", restHandler);

      // when - repeatedly release and recreate tenant A's scheduler across 3 generations
      ThreadGroup latestGroup = null;
      CompletableFuture<Void> grpcCompleted = null;
      CompletableFuture<Void> restCompleted = null;
      for (int generation = 1; generation <= 3; generation++) {
        final var group = new ThreadGroup("gateway-tenanta-gen-" + generation);
        final var scheduler =
            newScheduler(
                "tenanta-gen-" + generation, "gateway-tenanta-gen-" + generation + "-", group);
        scheduler.start();
        createdSchedulers.add(scheduler);
        currentTenantAScheduler.set(scheduler);
        latestGroup = group;

        grpcCompleted = new CompletableFuture<>();
        restCompleted = new CompletableFuture<>();
        final int pollsBefore = pollThreads.size();
        grpcHandler.activateJobs(
            requestFor("tenanta"), completingObserver(grpcCompleted), r -> {}, 30_000);
        restHandler.activateJobs(
            requestFor("tenanta"), completingObserver(restCompleted), r -> {}, 30_000);

        await("both gateways polled generation " + generation)
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () -> assertThat(pollThreads.size()).isGreaterThanOrEqualTo(pollsBefore + 2));

        // Subscription count must stay at exactly 2 (1 for gRPC, 1 for REST) across all generations
        assertThat(brokerClient.subscriptionCount("tenanta-jobsAvailable")).isEqualTo(2);

        if (generation < 3) {
          currentTenantAScheduler.set(null);
          scheduler.stop().get(10, TimeUnit.SECONDS);
        }
      }

      // then - notification wakes ONLY the current active generation (both gRPC and REST)
      pollThreads.clear();
      returnJobs.set(true);
      brokerClient.notifyAllSubscribers("tenanta-jobsAvailable", "test-job");

      grpcCompleted.get(10, TimeUnit.SECONDS);
      restCompleted.get(10, TimeUnit.SECONDS);
      assertThat(pollThreads).hasSize(2);
      final var expectedGroup = latestGroup;
      assertThat(pollThreads).allMatch(thread -> thread.getThreadGroup() == expectedGroup);
    } finally {
      for (final var scheduler : createdSchedulers) {
        try {
          scheduler.close();
        } catch (final Exception ignored) {
          // already stopped
        }
      }
    }
  }

  @Test
  void shouldNotAccumulateProbeSubscriptionsOnRepeatedTenantRecreation() throws Exception {
    // given
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    final var returnProbe = new AtomicBoolean(false);
    final var pollThreads = new CopyOnWriteArrayList<Thread>();
    brokerClient.registerHandler(
        BrokerActivateProbesRequest.class,
        request -> {
          pollThreads.add(Thread.currentThread());
          final var batch = new ProbeBatchRecord();
          if (returnProbe.get()) {
            batch.probeKeys().add().setValue(1L);
            batch.probes().add().setProbeId("probe-1");
          }
          return new BrokerResponse<>(batch, 1, 1L);
        });

    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>();
    final List<ActorScheduler> createdSchedulers = new ArrayList<>();
    final var longPollingCfg = new LongPollingCfg();
    longPollingCfg.setEnabled(true);
    longPollingCfg.setTimeout(30_000);

    try (final var sut =
        new LongPollingActivateProbesHandler(
            brokerClient,
            4 * 1024 * 1024,
            longPollingCfg,
            RuntimeException::new,
            RuntimeException::new,
            tenantId ->
                "tenanta".equals(tenantId)
                    ? Optional.ofNullable(currentTenantAScheduler.get())
                    : Optional.empty())) {
      startOnShared("ActivateProbesHandlerRest", sut);

      ThreadGroup latestGroup = null;
      CompletableFuture<Void> completed = null;
      for (int generation = 1; generation <= 3; generation++) {
        final var group = new ThreadGroup("gateway-probes-tenanta-gen-" + generation);
        final var scheduler =
            newScheduler(
                "tenanta-probes-gen-" + generation,
                "gateway-probes-tenanta-gen-" + generation + "-",
                group);
        scheduler.start();
        createdSchedulers.add(scheduler);
        currentTenantAScheduler.set(scheduler);
        latestGroup = group;

        completed = new CompletableFuture<>();
        final int pollsBefore = pollThreads.size();
        final var request =
            new BrokerActivateProbesRequest(List.of("probe-1"))
                .setWorker("worker")
                .setMaxProbesToActivate(1);
        request.setPartitionGroup("tenanta");
        sut.activateProbes(request, completingProbeObserver(completed), r -> {}, 30_000);

        await("probe handler polled generation " + generation)
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () -> assertThat(pollThreads.size()).isGreaterThanOrEqualTo(pollsBefore + 1));

        // Subscription count stays at 1 across repeated release/recreation
        assertThat(brokerClient.subscriptionCount("tenanta-probesAvailable")).isEqualTo(1);

        if (generation < 3) {
          currentTenantAScheduler.set(null);
          scheduler.stop().get(10, TimeUnit.SECONDS);
        }
      }

      // then - notification wakes ONLY the current active tenant handler
      pollThreads.clear();
      returnProbe.set(true);
      brokerClient.notifyAllSubscribers("tenanta-probesAvailable", "probe-1");

      completed.get(10, TimeUnit.SECONDS);
      assertThat(pollThreads).hasSize(1);
      assertThat(pollThreads.getFirst().getThreadGroup()).isSameAs(latestGroup);
    } finally {
      for (final var scheduler : createdSchedulers) {
        try {
          scheduler.close();
        } catch (final Exception ignored) {
          // already stopped
        }
      }
    }
  }

  @Test
  void shouldFailPendingJobLongPollsWhenTenantSchedulerRetires() throws Exception {
    // given - broker returns no jobs so the long poll stays pending for 30s
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    final var polled = new CountDownLatch(1);
    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        request -> {
          polled.countDown();
          return new BrokerResponse<>(new JobBatchRecord(), 1, 1L);
        });

    final var retiringGroup = new ThreadGroup("gateway-jobs-retire");
    final var retiringScheduler =
        newScheduler("tenanta-jobs-retire", "gateway-tenanta-jobs-retire-", retiringGroup);
    retiringScheduler.start();
    final var retirable = new RetirableSchedulingService(retiringScheduler);
    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>(retirable);

    try (final var sut =
        newLongPollingTenantAwareHandler(
            brokerClient,
            LongPollingMetricsDoc.GatewayProtocol.GRPC,
            tenantId ->
                "tenanta".equals(tenantId)
                    ? Optional.ofNullable(currentTenantAScheduler.get())
                    : Optional.empty())) {
      startOnShared("ActivateJobsHandlerGrpc", sut);

      final var completed = new CompletableFuture<Void>();
      sut.activateJobs(requestFor("tenanta"), completingObserver(completed), r -> {}, 30_000);
      assertThat(polled.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(completed).isNotDone();

      // when - retire tenant A's gateway scheduler while the long poll is pending
      currentTenantAScheduler.set(null);
      retirable.retireAndStop();

      // then - pending long poll fails immediately instead of waiting for its 30s timeout
      assertThat(completed)
          .failsWithin(5, TimeUnit.SECONDS)
          .withThrowableThat()
          .withMessageContaining("retired");
    }
  }

  @Test
  void shouldFailPendingProbeLongPollsWhenTenantSchedulerRetires() throws Exception {
    // given - broker returns no probes so the probe poll stays open for 30s
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    final var polled = new CountDownLatch(1);
    brokerClient.registerHandler(
        BrokerActivateProbesRequest.class,
        request -> {
          polled.countDown();
          return new BrokerResponse<>(new ProbeBatchRecord(), 1, 1L);
        });

    final var retiringGroup = new ThreadGroup("gateway-probes-retire");
    final var retiringScheduler =
        newScheduler("tenanta-probes-retire", "gateway-tenanta-probes-retire-", retiringGroup);
    retiringScheduler.start();
    final var retirable = new RetirableSchedulingService(retiringScheduler);
    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>(retirable);

    final var longPollingCfg = new LongPollingCfg();
    longPollingCfg.setEnabled(true);
    longPollingCfg.setTimeout(30_000);

    try (final var sut =
        new LongPollingActivateProbesHandler(
            brokerClient,
            4 * 1024 * 1024,
            longPollingCfg,
            RuntimeException::new,
            RuntimeException::new,
            tenantId ->
                "tenanta".equals(tenantId)
                    ? Optional.ofNullable(currentTenantAScheduler.get())
                    : Optional.empty())) {
      startOnShared("ActivateProbesHandlerRest", sut);

      final var completed = new CompletableFuture<Void>();
      final var request =
          new BrokerActivateProbesRequest(List.of("probe-1"))
              .setWorker("worker")
              .setMaxProbesToActivate(1);
      request.setPartitionGroup("tenanta");
      sut.activateProbes(request, completingProbeObserver(completed), r -> {}, 30_000);
      assertThat(polled.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(completed).isNotDone();

      // when - retire tenant A's gateway scheduler while the probe poll is open
      currentTenantAScheduler.set(null);
      retirable.retireAndStop();

      // then - pending probe poll fails immediately instead of waiting for its 30s timeout
      assertThat(completed)
          .failsWithin(5, TimeUnit.SECONDS)
          .withThrowableThat()
          .withMessageContaining("retired");
    }
  }

  @Test
  void shouldWakeSharedFallbackProbePollAfterTenantHandlerIsCreated() throws Exception {
    // given - tenant A initially has no local scheduler so poll 1 falls back to the shared handler
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    final var returnProbe = new AtomicBoolean(false);
    final var poll1Dispatched = new CountDownLatch(1);
    final var poll2Dispatched = new CountDownLatch(1);
    brokerClient.registerHandler(
        BrokerActivateProbesRequest.class,
        (final BrokerActivateProbesRequest request) -> {
          final var probeIds = request.getRequestWriter().getProbeIds();
          if (probeIds.contains("probe-1")) {
            poll1Dispatched.countDown();
          }
          if (probeIds.contains("probe-2")) {
            poll2Dispatched.countDown();
          }
          final var batch = new ProbeBatchRecord();
          if (returnProbe.get() && probeIds.contains("probe-1")) {
            batch.probeKeys().add().setValue(1L);
            batch.probes().add().setProbeId("probe-1");
          }
          return new BrokerResponse<>(batch, 1, 1L);
        });

    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>();
    final var longPollingCfg = new LongPollingCfg();
    longPollingCfg.setEnabled(true);
    longPollingCfg.setTimeout(30_000);

    try (final var sut =
        new LongPollingActivateProbesHandler(
            brokerClient,
            4 * 1024 * 1024,
            longPollingCfg,
            RuntimeException::new,
            RuntimeException::new,
            tenantId ->
                "tenanta".equals(tenantId)
                    ? Optional.ofNullable(currentTenantAScheduler.get())
                    : Optional.empty())) {
      startOnShared("ActivateProbesHandlerRest", sut);

      final var sharedPollCompleted = new CompletableFuture<Void>();
      final var sharedRequest =
          new BrokerActivateProbesRequest(List.of("probe-1"))
              .setWorker("worker")
              .setMaxProbesToActivate(1);
      sharedRequest.setPartitionGroup("tenanta");
      sut.activateProbes(
          sharedRequest, completingProbeObserver(sharedPollCompleted), r -> {}, 30_000);
      assertThat(poll1Dispatched.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(sharedPollCompleted).isNotDone();

      // when - tenant A's dedicated scheduler becomes available and a tenant handler is created
      currentTenantAScheduler.set(tenantAScheduler);
      final var tenantPollCompleted = new CompletableFuture<Void>();
      final var tenantRequest =
          new BrokerActivateProbesRequest(List.of("probe-2"))
              .setWorker("worker")
              .setMaxProbesToActivate(1);
      tenantRequest.setPartitionGroup("tenanta");
      sut.activateProbes(
          tenantRequest, completingProbeObserver(tenantPollCompleted), r -> {}, 30_000);
      assertThat(poll2Dispatched.await(5, TimeUnit.SECONDS)).isTrue();

      // and - a probe-available notification arrives for probe-1
      returnProbe.set(true);
      brokerClient.notifyAllSubscribers("tenanta-probesAvailable", "probe-1");

      // then - poll 1 waiting on the shared fallback handler still wakes and completes
      sharedPollCompleted.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldFailJobLongPollWhenTenantActorRetiresDuringAdmission() throws Exception {
    // given - tenant A's handler is active; pause the second request in setCancelHandler
    // (after delegate selection, right before actor.call) while retiring the tenant actor
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        request -> new BrokerResponse<>(new JobBatchRecord(), 1, 1L));

    final var retiringGroup = new ThreadGroup("gateway-jobs-admit-retire");
    final var retiringScheduler =
        newScheduler(
            "tenanta-jobs-admit-retire", "gateway-tenanta-jobs-admit-retire-", retiringGroup);
    retiringScheduler.start();
    final var retirable = new RetirableSchedulingService(retiringScheduler);
    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>(retirable);

    try (final var sut =
        newLongPollingTenantAwareHandler(
            brokerClient,
            LongPollingMetricsDoc.GatewayProtocol.REST,
            tenantId ->
                "tenanta".equals(tenantId)
                    ? Optional.ofNullable(currentTenantAScheduler.get())
                    : Optional.empty())) {
      startOnShared("ActivateJobsHandlerRest", sut);

      final var enteredAdmission = new CountDownLatch(1);
      final var allowSubmit = new CountDownLatch(1);
      final var completed = new CompletableFuture<Void>();

      // when - start activateJobs on another thread, pause after delegate selection, then retire
      final var admission =
          CompletableFuture.runAsync(
              () ->
                  sut.activateJobs(
                      requestFor("tenanta"),
                      completingObserver(completed),
                      ignored -> {
                        enteredAdmission.countDown();
                        try {
                          assertThat(allowSubmit.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (final InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      },
                      30_000));
      assertThat(enteredAdmission.await(5, TimeUnit.SECONDS)).isTrue();

      currentTenantAScheduler.set(null);
      retirable.retireAndStop();
      allowSubmit.countDown();
      admission.get(5, TimeUnit.SECONDS);

      // then - observer receives a terminal retirement error instead of hanging silently
      assertThat(completed)
          .failsWithin(5, TimeUnit.SECONDS)
          .withThrowableThat()
          .withMessageContaining("retired");
    }
  }

  @Test
  void shouldFailProbeLongPollWhenTenantActorRetiresDuringAdmission() throws Exception {
    // given - tenant A's probe handler is active; pause the request in setCancelHandler
    // (after delegate selection, right before actor.call) while retiring the tenant actor
    final var brokerClient = new SubscriptionTrackingBrokerClient();
    brokerClient.registerHandler(
        BrokerActivateProbesRequest.class,
        request -> new BrokerResponse<>(new ProbeBatchRecord(), 1, 1L));

    final var retiringGroup = new ThreadGroup("gateway-probes-admit-retire");
    final var retiringScheduler =
        newScheduler(
            "tenanta-probes-admit-retire", "gateway-tenanta-probes-admit-retire-", retiringGroup);
    retiringScheduler.start();
    final var retirable = new RetirableSchedulingService(retiringScheduler);
    final var currentTenantAScheduler = new AtomicReference<ActorSchedulingService>(retirable);

    final var longPollingCfg = new LongPollingCfg();
    longPollingCfg.setEnabled(true);
    longPollingCfg.setTimeout(30_000);

    try (final var sut =
        new LongPollingActivateProbesHandler(
            brokerClient,
            4 * 1024 * 1024,
            longPollingCfg,
            RuntimeException::new,
            RuntimeException::new,
            tenantId ->
                "tenanta".equals(tenantId)
                    ? Optional.ofNullable(currentTenantAScheduler.get())
                    : Optional.empty())) {
      startOnShared("ActivateProbesHandlerRest", sut);

      final var enteredAdmission = new CountDownLatch(1);
      final var allowSubmit = new CountDownLatch(1);
      final var completed = new CompletableFuture<Void>();
      final var request =
          new BrokerActivateProbesRequest(List.of("probe-1"))
              .setWorker("worker")
              .setMaxProbesToActivate(1);
      request.setPartitionGroup("tenanta");

      // when - start activateProbes on another thread, pause after delegate selection, then retire
      final var admission =
          CompletableFuture.runAsync(
              () ->
                  sut.activateProbes(
                      request,
                      completingProbeObserver(completed),
                      ignored -> {
                        enteredAdmission.countDown();
                        try {
                          assertThat(allowSubmit.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (final InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      },
                      30_000));
      assertThat(enteredAdmission.await(5, TimeUnit.SECONDS)).isTrue();

      currentTenantAScheduler.set(null);
      retirable.retireAndStop();
      allowSubmit.countDown();
      admission.get(5, TimeUnit.SECONDS);

      // then - observer receives a terminal retirement error instead of hanging silently
      assertThat(completed)
          .failsWithin(5, TimeUnit.SECONDS)
          .withThrowableThat()
          .withMessageContaining("retired");
    }
  }

  private void startOnShared(final String name, final Consumer<ActorControl> handler)
      throws Exception {
    final var started = new CompletableFuture<Void>();
    sharedScheduler.submitActor(
        Actor.newActor()
            .name(name)
            .actorStartedHandler(handler.andThen(ignored -> started.complete(null)))
            .build());
    started.get(10, TimeUnit.SECONDS);
  }

  private static TenantAwareActivateJobsHandler<String> newLongPollingTenantAwareHandler(
      final SubscriptionTrackingBrokerClient brokerClient,
      final LongPollingMetricsDoc.GatewayProtocol protocol,
      final java.util.function.Function<String, Optional<ActorSchedulingService>>
          tenantSchedulingServiceProvider) {
    final var metricsFactory = new LongPollingMetricsFactory(new SimpleMeterRegistry(), protocol);
    return new TenantAwareActivateJobsHandler<>(
        buildLongPollingHandler(brokerClient, metricsFactory, null),
        tenantId -> buildLongPollingHandler(brokerClient, metricsFactory, tenantId),
        "ActivateJobsHandler-" + protocol.name(),
        tenantSchedulingServiceProvider);
  }

  private static LongPollingActivateJobsHandler<String> buildLongPollingHandler(
      final SubscriptionTrackingBrokerClient brokerClient,
      final LongPollingMetricsFactory metricsFactory,
      final String scopedPhysicalTenantId) {
    return LongPollingActivateJobsHandler.<String>newBuilder()
        .setBrokerClient(brokerClient)
        .setMaxMessageSize(4 * 1024 * 1024)
        .setLongPollingTimeout(30_000)
        .setProbeTimeoutMillis(60_000)
        .setMinEmptyResponses(1)
        .setNotificationBatchWindow(Duration.ZERO)
        .setActivationResultMapper(
            response ->
                new JobActivationResult<>() {
                  @Override
                  public int getJobsCount() {
                    return response.brokerResponse().jobs().size();
                  }

                  @Override
                  public List<ActivatedJob> getJobs() {
                    return List.of();
                  }

                  @Override
                  public String getActivateJobsResponse() {
                    return "ok";
                  }

                  @Override
                  public List<ActivatedJob> getJobsToDefer() {
                    return List.of();
                  }
                })
        .setResourceExhaustedExceptionProvider(RuntimeException::new)
        .setRequestCanceledExceptionProvider(RuntimeException::new)
        .setMetricsFactory(metricsFactory)
        .setScopedPhysicalTenantId(scopedPhysicalTenantId)
        .build();
  }

  private static ResponseObserver<String> completingObserver(
      final CompletableFuture<Void> completed) {
    return new ResponseObserver<>() {
      @Override
      public void onCompleted() {
        completed.complete(null);
      }

      @Override
      public void onError(final Throwable t) {
        completed.completeExceptionally(t);
      }

      @Override
      public void onNext(final String response) {}

      @Override
      public boolean isCancelled() {
        return false;
      }
    };
  }

  private static ResponseObserver<ProbeBatchRecord> completingProbeObserver(
      final CompletableFuture<Void> completed) {
    return new ResponseObserver<>() {
      @Override
      public void onCompleted() {
        completed.complete(null);
      }

      @Override
      public void onError(final Throwable t) {
        completed.completeExceptionally(t);
      }

      @Override
      public void onNext(final ProbeBatchRecord response) {}

      @Override
      public boolean isCancelled() {
        return false;
      }
    };
  }

  private static final class SubscriptionTrackingBrokerClient implements BrokerClient {
    private final StubbedBrokerClient delegate = new StubbedBrokerClient();
    private final BrokerTopologyManager topologyManager = new StubbedTopologyManager(1);
    private final Map<TopicSubscriber, Consumer<String>> subscriptions = new ConcurrentHashMap<>();

    <RequestT extends BrokerRequest<?>, ResponseT extends BrokerResponse<?>> void registerHandler(
        final Class<?> requestType,
        final StubbedBrokerClient.RequestHandler<RequestT, ResponseT> requestHandler) {
      delegate.registerHandler(requestType, requestHandler);
    }

    @Override
    public Collection<ActorFuture<Void>> start() {
      return delegate.start();
    }

    @Override
    public void close() {
      delegate.close();
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequest(final BrokerRequest<T> request) {
      return delegate.sendRequest(request);
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequest(
        final BrokerRequest<T> request, final Duration requestTimeout) {
      return delegate.sendRequest(request, requestTimeout);
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
        final BrokerRequest<T> request) {
      return delegate.sendRequestWithRetry(request);
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
        final BrokerRequest<T> request, final Duration requestTimeout) {
      return delegate.sendRequestWithRetry(request, requestTimeout);
    }

    @Override
    public <T> void sendRequestWithRetry(
        final BrokerRequest<T> request,
        final BrokerResponseConsumer<T> responseConsumer,
        final Consumer<Throwable> throwableConsumer) {
      delegate.sendRequestWithRetry(request, responseConsumer, throwableConsumer);
    }

    @Override
    public BrokerTopologyManager getTopologyManager() {
      return topologyManager;
    }

    @Override
    public void subscribeJobAvailableNotification(
        final String topic, final Object subscriber, final Consumer<String> handler) {
      subscriptions.computeIfAbsent(new TopicSubscriber(topic, subscriber), ignored -> handler);
    }

    int subscriptionCount(final String topic) {
      return (int) subscriptions.keySet().stream().filter(k -> k.topic().equals(topic)).count();
    }

    void notifyAllSubscribers(final String topic, final String payload) {
      subscriptions.forEach(
          (key, handler) -> {
            if (key.topic().equals(topic)) {
              handler.accept(payload);
            }
          });
    }

    private record TopicSubscriber(String topic, Object subscriber) {}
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

  private static final class RetirableSchedulingService implements ActorSchedulingService {
    private final ActorScheduler delegate;
    private final Set<Actor> submitted = ConcurrentHashMap.newKeySet();

    private RetirableSchedulingService(final ActorScheduler delegate) {
      this.delegate = delegate;
    }

    @Override
    public ActorFuture<Void> submitActor(final Actor actor) {
      submitted.add(actor);
      return delegate.submitActor(actor);
    }

    @Override
    public ActorFuture<Void> submitActor(final Actor actor, final SchedulingHints schedulingHints) {
      submitted.add(actor);
      return delegate.submitActor(actor, schedulingHints);
    }

    private void retireAndStop() throws Exception {
      final var futures =
          submitted.stream()
              .filter(a -> !a.isActorClosed())
              .map(a -> a.closeAsync().toCompletableFuture())
              .toArray(CompletableFuture[]::new);
      CompletableFuture.allOf(futures).get(10, TimeUnit.SECONDS);
      delegate.stop().get(10, TimeUnit.SECONDS);
    }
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
