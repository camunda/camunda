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
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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
