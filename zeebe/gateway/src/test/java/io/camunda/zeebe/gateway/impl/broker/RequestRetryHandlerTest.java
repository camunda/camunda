/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.broker;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerErrorException;
import io.camunda.zeebe.broker.client.api.BrokerResponseConsumer;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.PartitionInRecoveryException;
import io.camunda.zeebe.broker.client.api.RequestDispatchStrategy;
import io.camunda.zeebe.broker.client.api.RequestRetriesExhaustedException;
import io.camunda.zeebe.broker.client.api.dto.BrokerError;
import io.camunda.zeebe.broker.client.api.dto.BrokerErrorResponse;
import io.camunda.zeebe.broker.client.api.dto.BrokerExecuteCommand;
import io.camunda.zeebe.broker.client.api.dto.BrokerRequest;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.broker.client.impl.RoundRobinDispatchStrategy;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.GlobalConfiguration;
import io.camunda.zeebe.dynamic.config.state.Mode;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupConfiguration;
import io.camunda.zeebe.dynamic.config.state.PhasedChangeState;
import io.camunda.zeebe.dynamic.config.state.RoutingState;
import io.camunda.zeebe.dynamic.config.state.RoutingState.MessageCorrelation;
import io.camunda.zeebe.dynamic.config.state.RoutingState.RequestHandling.ActivePartitions;
import io.camunda.zeebe.gateway.api.util.StubbedTopologyManager;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class RequestRetryHandlerTest {

  private static final int PARTITION_COUNT = 3;
  private static final BrokerMemberId BROKER = BrokerMemberId.from(0);

  private TestBrokerClient brokerClient;
  private RequestRetryHandler retryHandler;
  private StubbedTopologyManager topologyManager;

  @BeforeEach
  void setUp() {
    topologyManager = new StubbedTopologyManager(PARTITION_COUNT);
    brokerClient = new TestBrokerClient();
    // Use a deterministic round-robin starting at offset 0 → partitions 1, 2, 3, 1, ...
    final var dispatchStrategy = new RoundRobinDispatchStrategy(0);
    retryHandler = new RequestRetryHandler(brokerClient, topologyManager, dispatchStrategy);
  }

  @Test
  void shouldSendToFixedPartitionWhenDispatchStrategyIsPresent() {
    // given - a request with a specific dispatch strategy targeting partition 2
    final int targetPartition = 2;
    final var request = new TestBrokerRequest(Optional.of((__, partitionGroup) -> targetPartition));
    brokerClient.setResponse(new BrokerResponse<>("result", targetPartition, 1));

    // when
    final var result = new AtomicReference<String>();
    retryHandler.sendRequest(request, (key, response) -> result.set(response), error -> {});

    // then - the request was sent to the fixed partition
    assertThat(request.getPartitionId()).isEqualTo(targetPartition);
    assertThat(result.get()).isEqualTo("result");
  }

  @Test
  void shouldNotRetryOnOtherPartitionsWhenDispatchStrategyIsPresent() {
    // given - a request with a specific dispatch strategy that fails with a retryable error
    final int targetPartition = 2;
    final var request = new TestBrokerRequest(Optional.of((__, partitionGroup) -> targetPartition));
    brokerClient.setError(new ConnectException("connection refused"));

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then - the error is propagated without retrying on other partitions
    assertThat(error.get()).isInstanceOf(ConnectException.class);
    assertThat(brokerClient.sendCount.get()).isEqualTo(1);
  }

  @Test
  void shouldResendToFixedPartitionLeaderOnLeaderMismatch() {
    // given
    final var request = new TestBrokerRequest(Optional.of((__, partitionGroup) -> 2));
    brokerClient.setResponse(new BrokerResponse<>("result", 2, 1));

    // when
    retryHandler.sendRequest(request, (key, response) -> {}, error -> {});
    retryHandler.sendRequest(request, (key, response) -> {}, error -> {}, Duration.ofSeconds(5));

    // then
    assertThat(brokerClient.sendWithRetryCount).hasValue(2);
  }

  @Test
  void shouldRetryOnOtherPartitionsWhenNoDispatchStrategy() {
    // given - a request without a dispatch strategy that fails with a retryable error
    final var request = new TestBrokerRequest(Optional.empty());
    brokerClient.setError(new ConnectException("connection refused"));

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then - the request was retried on all partitions
    assertThat(brokerClient.sendCount.get()).isEqualTo(PARTITION_COUNT);
  }

  @Test
  void shouldRetryOnNextRoundRobinPartitionOnResourceExhausted() {
    // given - a broker client that fails with RESOURCE_EXHAUSTED on the first attempt
    final var request = new TestBrokerRequest(Optional.empty());
    final var exhaustedResponse =
        new BrokerErrorResponse<String>(
            new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure"));
    brokerClient.respondOnPartitionThenSucceed(exhaustedResponse);

    // when
    final var result = new AtomicReference<String>();
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> result.set(response), error::set);

    // then - first attempt hit partition 1, retry hit partition 2 (round-robin from offset 0)
    assertThat(error.get()).isNull();
    assertThat(result.get()).isEqualTo("result");
    assertThat(brokerClient.partitionsHit).containsExactly(1, 2);
  }

  @Test
  void shouldKeepBrokerErrorDetailsWhenRetriesAreExhausted() {
    // given
    final var request = new TestBrokerRequest(Optional.empty());
    brokerClient.setResponse(
        new BrokerErrorResponse<>(new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure")));

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then
    assertThat(error.get()).isInstanceOf(RequestRetriesExhaustedException.class);
    assertThat(error.get().getSuppressed())
        .hasSize(PARTITION_COUNT)
        .allSatisfy(
            suppressed ->
                assertThat(suppressed)
                    .isInstanceOfSatisfying(
                        BrokerErrorException.class,
                        brokerError ->
                            assertThat(brokerError.getError().getCode())
                                .isEqualTo(ErrorCode.RESOURCE_EXHAUSTED)));
  }

  @Test
  void shouldNotSpinWhenActivePartitionsFewerThanTopologyCount() {
    // given - topology reports 3 partitions, but the strategy always returns partition 1
    // (e.g. only one active partition in routing state)
    final RequestDispatchStrategy fixedStrategy = (ignored, partitionGroup) -> 1;
    final var handler = new RequestRetryHandler(brokerClient, topologyManager, fixedStrategy);
    final var request = new TestBrokerRequest(Optional.empty());
    brokerClient.setError(new ConnectException("connection refused"));

    // when
    final var error = new AtomicReference<Throwable>();
    handler.sendRequest(request, (key, response) -> {}, error::set);

    // then - tried partition 1 once, detected the strategy is cycling, gave up
    assertThat(brokerClient.sendCount.get()).isEqualTo(1);
    assertThat(error.get()).isInstanceOf(RequestRetriesExhaustedException.class);
  }

  @Test
  void shouldPropagateStrategyExceptionWhenDispatchStrategyFails() {
    // given - a request whose dispatch strategy throws
    final var request =
        new TestBrokerRequest(
            Optional.of(
                (__, partitionGroup) -> {
                  throw new RuntimeException("no topology");
                }));

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then - the exception from the strategy is propagated
    assertThat(error.get()).isInstanceOf(RuntimeException.class).hasMessage("no topology");
    assertThat(brokerClient.sendCount.get()).isEqualTo(0);
  }

  @Test
  void shouldPassRequestPartitionGroupToFixedPartitionDispatchStrategy() {
    // given - a request for a non-default group with its own dispatch strategy
    final var groupRef = new AtomicReference<String>();
    final var request =
        new TestBrokerRequest(
            Optional.of(
                (__, partitionGroup) -> {
                  groupRef.set(partitionGroup);
                  return 2;
                }));
    request.setPartitionGroup("tenant-b");
    brokerClient.setResponse(new BrokerResponse<>("result", 2, 1));

    // when
    retryHandler.sendRequest(request, (key, response) -> {}, error -> {});

    // then - the strategy received the request's partition group
    assertThat(groupRef).hasValue("tenant-b");
  }

  @Test
  void shouldPassRequestPartitionGroupToRetryDispatchStrategy() {
    // given - a request for a non-default group without its own dispatch strategy
    final var groups = new ArrayList<String>();
    final RequestDispatchStrategy recordingStrategy =
        (__, partitionGroup) -> {
          groups.add(partitionGroup);
          return 1;
        };
    final var handler = new RequestRetryHandler(brokerClient, topologyManager, recordingStrategy);
    final var request = new TestBrokerRequest(Optional.empty());
    request.setPartitionGroup("tenant-b");
    brokerClient.setResponse(new BrokerResponse<>("result", 1, 1));

    // when
    handler.sendRequest(request, (key, response) -> {}, error -> {});

    // then - the retry strategy received the request's partition group
    assertThat(groups).containsExactly("tenant-b");
  }

  @Test
  void shouldPropagateSampledTraceContextAcrossPartitionRetries() {
    // given - attempt 1 completes asynchronously without the caller's thread-local context
    final var traceId = "0af7651916cd43dd8448eb211c80319c";
    final var sampledParent =
        Span.wrap(
            SpanContext.create(
                traceId, "b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault()));
    final var firstAttempt = new CompletableFuture<BrokerResponse<String>>();
    final var seenTraceIds = new ArrayList<String>();
    final var request = new TestBrokerRequest(Optional.empty());
    final var handler =
        new RequestRetryHandler(
            new TestBrokerClient() {
              @Override
              @SuppressWarnings("unchecked")
              public <T> CompletableFuture<BrokerResponse<T>> sendRequest(
                  final BrokerRequest<T> req) {
                seenTraceIds.add(Span.current().getSpanContext().getTraceId());
                if (sendCount.incrementAndGet() == 1) {
                  return (CompletableFuture<BrokerResponse<T>>) (CompletableFuture<?>) firstAttempt;
                }
                return CompletableFuture.completedFuture(
                    (BrokerResponse<T>) new BrokerResponse<>("ok", req.getPartitionId(), 1));
              }
            },
            topologyManager,
            new RoundRobinDispatchStrategy(0));

    // when - send under a sampled span, then complete attempt 1 outside that scope
    final var result = new AtomicReference<String>();
    try (final var ignored = sampledParent.makeCurrent()) {
      handler.sendRequest(request, (key, response) -> result.set(response), error -> {});
    }
    firstAttempt.complete(
        new BrokerErrorResponse<>(new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure")));

    // then - both attempts ran with the sampled parent context
    assertThat(result.get()).isEqualTo("ok");
    assertThat(seenTraceIds).containsExactly(traceId, traceId);
  }

  @Test
  void shouldReportRecoveryWhenEveryPartitionIsRecovering() {
    // given - every partition lost its leader because its only replica is recovering
    final var request = new TestBrokerRequest(Optional.empty());
    putBrokerInMode(Mode.RECOVERING);
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      topologyManager.addPartitionInactive(partitionId, BROKER);
    }

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then - the caller learns about the recovery instead of seeing back pressure
    assertThat(error.get())
        .isInstanceOf(PartitionInRecoveryException.class)
        .hasMessage("Partition 1 is currently in recovery mode.");
    assertThat(brokerClient.sendCount).hasValue(0);
  }

  @Test
  void shouldReportRecoveryOfUntriedPartitionAfterOthersRejectedTheRequest() {
    // given - partition 3 is recovering, the others answer with back pressure
    final var request = new TestBrokerRequest(Optional.empty());
    putBrokerInMode(Mode.RECOVERING);
    topologyManager.addPartitionInactive(3, BROKER);
    brokerClient.setResponse(
        new BrokerErrorResponse<>(new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure")));

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then
    assertThat(brokerClient.partitionsHit).containsExactly(1, 2);
    assertThat(error.get())
        .isInstanceOf(PartitionInRecoveryException.class)
        .hasMessage("Partition 3 is currently in recovery mode.");
    assertThat(error.get().getSuppressed()).hasSize(2);
  }

  @Test
  void shouldNotReportRecoveryOfPartitionThatDoesNotAcceptRequests() {
    // given - partition 3 is recovering but the routing state does not send requests to it yet,
    // while the partitions that do accept requests answer with back pressure
    final var request = new TestBrokerRequest(Optional.empty());
    putBrokerInMode(
        Mode.RECOVERING,
        new RoutingState(
            1, new ActivePartitions(2, Set.of(), Set.of()), new MessageCorrelation.HashMod(2)));
    topologyManager.addPartitionInactive(3, BROKER);
    brokerClient.setResponse(
        new BrokerErrorResponse<>(new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure")));

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then
    assertThat(brokerClient.partitionsHit).containsExactly(1, 2);
    assertThat(error.get()).isInstanceOf(RequestRetriesExhaustedException.class);
  }

  @Test
  void shouldReportExhaustedRetriesWhenLeaderlessPartitionsAreNotRecovering() {
    // given - partitions have no leader, but their replica is processing (e.g. an election)
    final var request = new TestBrokerRequest(Optional.empty());
    putBrokerInMode(Mode.PROCESSING);
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      topologyManager.addPartitionInactive(partitionId, BROKER);
    }

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then
    assertThat(error.get()).isInstanceOf(RequestRetriesExhaustedException.class);
  }

  @Test
  void shouldReportExhaustedRetriesWhenClusterConfigurationIsUnknown() {
    // given - no partition has a leader and this gateway has no cluster configuration yet
    final var request = new TestBrokerRequest(Optional.empty());
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      topologyManager.addPartitionInactive(partitionId, BROKER);
    }

    // when
    final var error = new AtomicReference<Throwable>();
    retryHandler.sendRequest(request, (key, response) -> {}, error::set);

    // then
    assertThat(error.get()).isInstanceOf(RequestRetriesExhaustedException.class);
  }

  private void putBrokerInMode(final Mode mode) {
    putBrokerInMode(mode, null);
  }

  private void putBrokerInMode(final Mode mode, final @Nullable RoutingState routingState) {
    var group =
        PartitionGroupConfiguration.empty(0)
            .addMember(BROKER.memberId(), BrokerPartitionState.initialize(Map.of()).setMode(mode));
    if (routingState != null) {
      group = group.setRoutingState(routingState);
    }
    topologyManager.setClusterConfiguration(
        new CurrentClusterConfiguration(
            CurrentClusterConfiguration.INITIAL_VERSION,
            GlobalConfiguration.uninitialized(),
            Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, group),
            PhasedChangeState.empty()));
  }

  private static class TestBrokerClient implements BrokerClient {
    final AtomicInteger sendCount = new AtomicInteger(0);
    final AtomicInteger sendWithRetryCount = new AtomicInteger(0);
    final List<Integer> partitionsHit = new ArrayList<>();
    private BrokerResponse<String> response;
    private Throwable error;
    private BrokerResponse<String> failFirstResponse;

    void setResponse(final BrokerResponse<String> response) {
      this.response = response;
      error = null;
    }

    void setError(final Throwable error) {
      this.error = error;
      response = null;
    }

    void respondOnPartitionThenSucceed(final BrokerResponse<String> firstResponse) {
      failFirstResponse = firstResponse;
      response = new BrokerResponse<>("result", 1, 1);
      error = null;
    }

    @Override
    public Collection<ActorFuture<Void>> start() {
      return java.util.List.of();
    }

    @Override
    public void close() {}

    @Override
    @SuppressWarnings("unchecked")
    public <T> CompletableFuture<BrokerResponse<T>> sendRequest(final BrokerRequest<T> request) {
      final int count = sendCount.incrementAndGet();
      partitionsHit.add(request.getPartitionId());
      if (error != null) {
        return CompletableFuture.failedFuture(error);
      }
      if (failFirstResponse != null && count == 1) {
        return CompletableFuture.completedFuture((BrokerResponse<T>) failFirstResponse);
      }
      return CompletableFuture.completedFuture((BrokerResponse<T>) response);
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequest(
        final BrokerRequest<T> request, final java.time.Duration requestTimeout) {
      return sendRequest(request);
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
        final BrokerRequest<T> request) {
      sendWithRetryCount.incrementAndGet();
      return sendRequest(request);
    }

    @Override
    public <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
        final BrokerRequest<T> request, final java.time.Duration requestTimeout) {
      sendWithRetryCount.incrementAndGet();
      return sendRequest(request);
    }

    @Override
    public <T> void sendRequestWithRetry(
        final BrokerRequest<T> request,
        final BrokerResponseConsumer<T> responseConsumer,
        final Consumer<Throwable> throwableConsumer) {
      sendRequest(request)
          .whenComplete(
              (resp, err) -> {
                if (err != null) {
                  throwableConsumer.accept(err);
                } else {
                  responseConsumer.accept(resp.getKey(), resp.getResponse());
                }
              });
    }

    @Override
    public BrokerTopologyManager getTopologyManager() {
      return null;
    }

    @Override
    public void subscribeJobAvailableNotification(
        final String topic, final Object subscriber, final Consumer<String> handler) {}

    @Override
    public void subscribeJobActivationCancellation(
        final String topic, final Object subscriber, final Consumer<String> handler) {}

    @Override
    public void broadcastJobActivationCancellation(final String topic, final String payload) {}
  }

  private static class TestBrokerRequest extends BrokerExecuteCommand<String> {
    private final Optional<RequestDispatchStrategy> strategy;

    TestBrokerRequest(final Optional<RequestDispatchStrategy> strategy) {
      super(ValueType.PROCESS_INSTANCE_CREATION, ProcessInstanceCreationIntent.CREATE);
      this.strategy = strategy;
      // requests must always carry a partition group; tests that verify multi-tenant routing
      // override this with their own tenant id
      setPartitionGroup(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    }

    @Override
    public BufferWriter getRequestWriter() {
      return null;
    }

    @Override
    protected String toResponseDto(final DirectBuffer buffer) {
      return null;
    }

    @Override
    public Optional<RequestDispatchStrategy> requestDispatchStrategy() {
      return strategy;
    }
  }
}
