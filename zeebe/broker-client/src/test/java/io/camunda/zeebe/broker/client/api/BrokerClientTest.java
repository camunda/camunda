/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.client.api;

import static io.camunda.zeebe.broker.client.BrokerMemberIds.ONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.ClusterMembershipEvent;
import io.atomix.cluster.ClusterMembershipEvent.Type;
import io.atomix.cluster.discovery.BootstrapDiscoveryProvider;
import io.atomix.utils.net.Address;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.client.api.dto.BrokerError;
import io.camunda.zeebe.broker.client.api.dto.BrokerExecuteCommand;
import io.camunda.zeebe.broker.client.api.dto.BrokerRejection;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.broker.client.impl.BrokerClientImpl;
import io.camunda.zeebe.broker.client.impl.BrokerTopologyManagerImpl;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.BrokerState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.Mode;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import io.camunda.zeebe.dynamic.config.util.DefaultTenantConfiguration;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.test.broker.protocol.brokerapi.ExecuteCommandRequest;
import io.camunda.zeebe.test.broker.protocol.brokerapi.StubBroker;
import io.camunda.zeebe.test.util.socket.SocketUtil;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.awaitility.Awaitility;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public final class BrokerClientTest {

  @RegisterExtension private final OpenTelemetryExtension otel = OpenTelemetryExtension.create();
  private final ActorScheduler actorScheduler = ActorScheduler.newActorScheduler().build();
  private final StubBroker broker = new StubBroker().start();
  private BrokerClient client;
  private AtomixCluster atomixCluster;
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  // keep as field to ensure it gets closed at the end
  @SuppressWarnings({"FieldCanBeLocal", "Unused"})
  private BrokerTopologyManagerImpl topologyManager;

  @AfterEach
  void afterEach() {
    // We need to make sure that the Actor is closed last, otherwise we end up in a deadlock
    // Thus, usage of @AutoClose is not possible, as there are no guarantees about ordering
    CloseHelper.quietCloseAll(topologyManager, atomixCluster, broker, client, actorScheduler);
  }

  @BeforeEach
  void beforeEach() {
    final var meterRegistry = new SimpleMeterRegistry();
    final var brokerAddress =
        Address.from(broker.getCurrentStubHost(), broker.getCurrentStubPort());
    final var membership = BootstrapDiscoveryProvider.builder().withNodes(brokerAddress).build();
    atomixCluster =
        AtomixCluster.builder(meterRegistry)
            .withPort(SocketUtil.getNextAddress().getPort())
            .withMembershipProvider(membership)
            .withClusterId(broker.clusterId())
            .build();
    atomixCluster.start().join();
    actorScheduler.start();

    final var topologyManager =
        new BrokerTopologyManagerImpl(
            () -> atomixCluster.getMembershipService().getMembers(),
            new BrokerClientTopologyMetrics(meterRegistry));
    this.topologyManager = topologyManager;
    actorScheduler.submitActor(topologyManager).join();
    atomixCluster.getMembershipService().addListener(topologyManager);

    final var clusterTopology =
        DefaultTenantConfiguration.init()
            .addMember(broker.member().id(), Map.of(1, PartitionState.active(1, null)))
            .configuration();

    topologyManager.onClusterConfigurationUpdated(clusterTopology);
    topologyManager.event(new ClusterMembershipEvent(Type.MEMBER_ADDED, broker.member()));
    Awaitility.await("Topology is updated")
        .untilAsserted(
            () -> assertThat(topologyManager.getTopology().getLeaderForPartition(1)).isNotNull());

    client =
        new BrokerClientImpl(
            Duration.ofSeconds(5),
            atomixCluster.getMessagingService(),
            atomixCluster.getEventService(),
            actorScheduler,
            topologyManager,
            new BrokerClientRequestMetrics(meterRegistry),
            otel.getOpenTelemetry());
    client.start().forEach(ActorFuture::join);
  }

  @Test
  void shouldReturnErrorOnRequestFailure() {
    // given
    registerError(broker, ErrorCode.INTERNAL_ERROR, "test");

    // when
    final var result = client.sendRequestWithRetry(new TestCommand());

    // then
    final var receivedCommandRequests = broker.getReceivedCommandRequests();
    assertThat(result)
        .succeedsWithin(Duration.ofSeconds(10))
        .extracting(BrokerResponse::getError)
        .isEqualTo(new BrokerError(ErrorCode.INTERNAL_ERROR, "test"));
    assertThat(receivedCommandRequests).hasSize(1);
    receivedCommandRequests.forEach(
        request -> {
          assertThat(request.valueType()).isEqualTo(TestCommand.VALUE_TYPE);
          assertThat(request.intent()).isEqualTo(TestCommand.INTENT);
        });
  }

  @Test
  void shouldStartClientSpanAndPropagateItsContext() {
    // given
    registerSuccessResponse(broker);
    final var request = new TestCommand();

    // when
    final var parent = withSampledParent(() -> client.sendRequestWithRetry(request).join());

    // then
    final SpanData clientSpan = singleClientSpan();
    assertThat(clientSpan.getName())
        .isEqualTo("camunda.broker_client " + request.getType().replace('#', ' '));
    assertThat(clientSpan.getTraceId()).isEqualTo(parent.getSpanContext().getTraceId());
    assertThat(clientSpan.getParentSpanId()).isEqualTo(parent.getSpanContext().getSpanId());
    assertThat(clientSpan.getAttributes().get(AttributeKey.stringKey("camunda.physical_tenant.id")))
        .isEqualTo("default");
    assertThat(clientSpan.getAttributes().get(AttributeKey.longKey("camunda.partition.id")))
        .isEqualTo(1L);
    assertThat(clientSpan.getAttributes().get(AttributeKey.stringKey("camunda.broker.id")))
        .isNotBlank();
    assertThat(clientSpan.getAttributes().get(AttributeKey.stringKey("camunda.value_type")))
        .isEqualTo(TestCommand.VALUE_TYPE.name());
    assertThat(clientSpan.getAttributes().get(AttributeKey.stringKey("camunda.intent")))
        .isEqualTo(TestCommand.INTENT.name());
    assertThat(broker.getReceivedCommandRequests())
        .singleElement()
        .extracting(ExecuteCommandRequest::traceContext)
        .asString()
        .startsWith("00-%s-%s-".formatted(clientSpan.getTraceId(), clientSpan.getSpanId()));
  }

  @Test
  void shouldNotPropagateTraceContextWhenUnsampledOrReusedUntraced() {
    // given
    registerSuccessResponse(broker);
    final var request = new TestCommand();
    final var unsampled =
        Span.wrap(
            SpanContext.create(
                "0af7651916cd43dd8448eb211c80319c",
                "b7ad6b7169203331",
                TraceFlags.getDefault(),
                TraceState.getDefault()));

    // when - unsampled parent, then sampled, then reused without any parent
    try (final var ignored = unsampled.makeCurrent()) {
      client.sendRequestWithRetry(request).join();
    }
    assertThat(broker.getReceivedCommandRequests().getLast().traceContext()).isEmpty();
    assertThat(otel.getSpans()).isEmpty();

    withSampledParent(() -> client.sendRequestWithRetry(request).join());
    otel.clearSpans();
    client.sendRequestWithRetry(request).join();

    // then - stale traceparent was cleared on the untraced reuse
    assertThat(broker.getReceivedCommandRequests().getLast().traceContext()).isEmpty();
    assertThat(otel.getSpans()).isEmpty();
  }

  @Test
  void shouldEndSpanWhenSerializationFails() {
    // given
    final var failingRequest =
        new TestCommand() {
          @Override
          public void serializeValue() {
            throw new IllegalStateException("serialization boom");
          }
        };
    failingRequest.setPartitionGroup("tenant-a");

    // when
    withSampledParent(
        () ->
            assertThatThrownBy(() -> client.sendRequest(failingRequest))
                .isInstanceOf(IllegalStateException.class));

    // then
    final var clientSpan = singleClientSpan();
    assertThat(clientSpan.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(clientSpan.getAttributes().get(AttributeKey.stringKey("camunda.physical_tenant.id")))
        .isEqualTo("tenant-a");
  }

  @Test
  void shouldMarkClientSpanAsFailedOnErrorResponse() {
    // given
    registerError(broker, ErrorCode.INTERNAL_ERROR, "test");

    // when
    withSampledParent(() -> client.sendRequest(new TestCommand()).join());

    // then
    final var clientSpan = singleClientSpan();
    assertThat(clientSpan.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    assertThat(clientSpan.getAttributes().get(AttributeKey.stringKey("camunda.error.code")))
        .isEqualTo(ErrorCode.INTERNAL_ERROR.name());
  }

  private Span withSampledParent(final Runnable action) {
    final var parent = otel.getOpenTelemetry().getTracer("test").spanBuilder("parent").startSpan();
    try (final var ignored = parent.makeCurrent()) {
      action.run();
    } finally {
      parent.end();
    }
    return parent;
  }

  private SpanData singleClientSpan() {
    return otel.getSpans().stream()
        .filter(span -> span.getKind() == SpanKind.CLIENT)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void shouldReturnErrorOnReadResponseFailure() {
    // given
    final var error = new RuntimeException("Catch Me");
    final var request =
        new TestCommand() {
          @Override
          protected UnifiedRecordValue toResponseDto(final DirectBuffer buffer) {
            throw error;
          }
        };
    registerSuccessResponse(broker);

    // when
    final Future<?> response = client.sendRequestWithRetry(request);

    // then
    assertThat(response)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(BrokerResponseException.class)
        .havingRootCause()
        .isSameAs(error);
  }

  @Test
  void shouldTimeoutIfPartitionLeaderMismatchResponse() {
    // given
    registerError(broker, ErrorCode.PARTITION_LEADER_MISMATCH, "");

    // when
    final Future<?> response = client.sendRequestWithRetry(new TestCommand());

    // then
    // when the partition is repeatedly not found, the client loops
    // over refreshing the topology and making a request that fails and so on. The timeout
    // kicks in at any point in that loop, so we cannot assert the exact error message anymore
    // specifically. It is also possible that Atomix times out beforehand if we calculated a very
    // small timeout for the request, e.g. < 50ms, so we also cannot assert the value of the
    // timeout
    assertThat(response)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(TimeoutException.class);
  }

  @Test
  void shouldNotTimeoutIfPartitionLeaderMismatchResponseWhenRetryDisabled() {
    // given
    registerError(broker, ErrorCode.PARTITION_LEADER_MISMATCH, "");

    // when
    final var response = client.sendRequest(new TestCommand());

    // then
    assertThat(response)
        .succeedsWithin(Duration.ofSeconds(10))
        .extracting(BrokerResponse::getError)
        .isEqualTo(new BrokerError(ErrorCode.PARTITION_LEADER_MISMATCH, ""));
  }

  @Test
  void shouldCloseIdempotently() {
    // given
    client.close();

    // when - then
    assertThatCode(() -> client.close()).doesNotThrowAnyException();
  }

  @Test
  void shouldThrowExceptionOnTimeout() {
    // given
    broker.onExecuteCommandRequest(TestCommand.VALUE_TYPE, TestCommand.INTENT).doNotRespond();

    // when
    final var request = new TestCommand();
    request.setPartitionId(1);
    final Future<?> response = client.sendRequestWithRetry(request, Duration.ofMillis(100));

    // then
    assertThat(response)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withRootCauseInstanceOf(TimeoutException.class);
  }

  @Test
  void shouldThrowExceptionWhenPartitionNotFound() {
    // given
    final var request = new TestCommand();
    request.setPartitionId(0);

    // when
    final Future<?> response = client.sendRequestWithRetry(request);

    // then
    final var expected =
        "Expected to execute command on partition 0, but either it does not exist, or the gateway is not yet aware of it";
    assertThat(response)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(PartitionNotFoundException.class)
        .withMessageContaining(expected);
  }

  @Test
  void shouldRouteBrokerRejectionToCallbackThrowableConsumer() {
    // given
    final AtomicReference<Throwable> errorRef = new AtomicReference<>();
    broker
        .onExecuteCommandRequest(TestCommand.VALUE_TYPE, TestCommand.INTENT)
        .respondWith()
        .rejection(RejectionType.INVALID_ARGUMENT, "foo")
        .value(null)
        .register();

    // when
    client.sendRequestWithRetry(
        new TestCommand(), (key, response) -> fail("should reject"), errorRef::set);

    // then
    Awaitility.await("callback throwable received")
        .untilAsserted(
            () -> {
              assertThat(errorRef.get()).isInstanceOf(BrokerRejectionException.class);
            });
  }

  @Test
  void shouldReturnRejectionWithCorrectTypeAndReason() {
    // given
    final var request = new TestCommand(1L);
    broker
        .onExecuteCommandRequest(TestCommand.VALUE_TYPE, TestCommand.INTENT)
        .respondWith()
        .event()
        .intent(TestCommand.INTENT)
        .key(ExecuteCommandRequest::key)
        .rejection(RejectionType.INVALID_ARGUMENT, "foo")
        .value()
        .allOf(ExecuteCommandRequest::getCommand)
        .done()
        .register();

    // when
    final var responseFuture = client.sendRequestWithRetry(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofSeconds(10))
        .extracting(BrokerResponse::getRejection)
        .isEqualTo(
            new BrokerRejection(TestCommand.INTENT, -1, RejectionType.INVALID_ARGUMENT, "foo"));
  }

  @Test
  void shouldReturnRejectionWithCorrectTypeAndReasonAndIgnoreValue() {
    // given
    final var request = new TestCommand(1L);
    broker
        .onExecuteCommandRequest(TestCommand.VALUE_TYPE, TestCommand.INTENT)
        .respondWith()
        .event()
        .intent(TestCommand.INTENT)
        .key(ExecuteCommandRequest::key)
        .rejection(RejectionType.INVALID_ARGUMENT, "foo")
        .value(null) // value is ignored when reading a rejection
        .register();

    // when
    final var responseFuture = client.sendRequestWithRetry(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofSeconds(10))
        .extracting(BrokerResponse::getRejection)
        .isEqualTo(
            new BrokerRejection(TestCommand.INTENT, -1, RejectionType.INVALID_ARGUMENT, "foo"));
  }

  @Test
  void shouldPassTopologyManagerToDispatchStrategy() {
    // given
    final AtomicReference<BrokerTopologyManager> managerRef = new AtomicReference<>();
    final var request =
        new TestCommand(
            1L,
            (topologyManager, partitionGroup) -> {
              managerRef.set(topologyManager);
              return 1;
            });

    // when
    final var responseFuture = client.sendRequest(request);

    // then
    assertThat(responseFuture).failsWithin(Duration.ofSeconds(10));
    assertThat(managerRef).hasValue(topologyManager);
  }

  @Test
  void shouldPassPartitionGroupToDispatchStrategy() {
    // given
    final AtomicReference<String> groupRef = new AtomicReference<>();
    final var request =
        new TestCommand(
            1L,
            (topologyManager, partitionGroup) -> {
              groupRef.set(partitionGroup);
              return 1;
            });
    request.setPartitionGroup("tenant-b");

    // when
    final var responseFuture = client.sendRequest(request);

    // then
    assertThat(responseFuture).failsWithin(Duration.ofSeconds(10));
    assertThat(groupRef).hasValue("tenant-b");
  }

  @Test
  void shouldRejectRequestWithoutPartitionGroup() {
    // given - a request whose partition group (physical tenant) was never set
    final var request = TestCommand.withUnsetPartitionGroup();

    // when / then - the request fails instead of being routed to the default tenant
    assertThatThrownBy(() -> client.sendRequest(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no partition group (physical tenant) was set")
        .hasMessageContaining(request.getType());
    assertThat(broker.getReceivedCommandRequests()).isEmpty();
  }

  @Test
  void shouldFailRequestAddressingPartitionOfUnknownGroup() {
    // given - a request addressing a partition that only exists in the default group
    final var request = new TestCommand();
    request.setPartitionId(1);
    request.setPartitionGroup("unknown-group");

    // when
    final Future<?> response = client.sendRequest(request);

    // then
    assertThat(response)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(PartitionNotFoundException.class);
  }

  @Test
  void shouldReceiveJobAvailableNotification() {
    // given
    final AtomicReference<String> messageRef = new AtomicReference<>();
    client.subscribeJobAvailableNotification("foo", new Object(), messageRef::set);

    // when
    atomixCluster.getEventService().broadcast("foo", "bar");

    // then
    Awaitility.await("until notification received")
        .untilAtomic(messageRef, Matchers.equalTo("bar"));
  }

  @Test
  void shouldSubscribeToJobAvailableTopicOnlyOnceOnRepeatedCallsFromSameSubscriber() {
    // given — a repeated subscribe for the same topic from the same subscriber, as happens when a
    // physical-tenant-aware caller lazily (re-)subscribes on every request rather than tracking
    // subscriptions itself
    final var subscriber = new Object();
    client.subscribeJobAvailableNotification("foo", subscriber, ignored -> {});
    client.subscribeJobAvailableNotification("foo", subscriber, ignored -> {});

    // then — only one subscription was registered with the event service, not two
    Awaitility.await("subscription is registered")
        .untilAsserted(
            () -> assertThat(atomixCluster.getEventService().getSubscriptions("foo")).hasSize(1));
  }

  @Test
  void shouldSubscribeIndependentlyPerSubscriberForTheSameTopic() {
    // given — two distinct callers (e.g. the gRPC and REST gateways) subscribing to the same
    // topic; neither should silently drop the other's handler
    final AtomicReference<String> firstMessage = new AtomicReference<>();
    final AtomicReference<String> secondMessage = new AtomicReference<>();
    client.subscribeJobAvailableNotification("foo", new Object(), firstMessage::set);
    client.subscribeJobAvailableNotification("foo", new Object(), secondMessage::set);

    // when
    atomixCluster.getEventService().broadcast("foo", "bar");

    // then — both subscribers were registered and both were notified
    Awaitility.await("both subscriptions are registered")
        .untilAsserted(
            () -> assertThat(atomixCluster.getEventService().getSubscriptions("foo")).hasSize(2));
    Awaitility.await("first subscriber received notification")
        .untilAtomic(firstMessage, Matchers.equalTo("bar"));
    Awaitility.await("second subscriber received notification")
        .untilAtomic(secondMessage, Matchers.equalTo("bar"));
  }

  @Test
  void shouldReceiveBroadcastJobActivationCancellation() {
    // given
    final AtomicReference<String> messageRef = new AtomicReference<>();
    client.subscribeJobActivationCancellation("cancel", new Object(), messageRef::set);
    Awaitility.await("subscription is registered")
        .untilAsserted(
            () ->
                assertThat(atomixCluster.getEventService().getSubscriptions("cancel")).hasSize(1));

    // when
    client.broadcastJobActivationCancellation("cancel", "worker-1");

    // then
    Awaitility.await("until cancellation received")
        .untilAtomic(messageRef, Matchers.equalTo("worker-1"));
  }

  @Test
  void shouldCloseJobActivationCancellationSubscriptionsOnClose() {
    // given
    client.subscribeJobActivationCancellation("cancel", new Object(), ignored -> {});
    Awaitility.await("subscription is registered")
        .untilAsserted(
            () ->
                assertThat(atomixCluster.getEventService().getSubscriptions("cancel"))
                    .isNotEmpty());

    // when
    client.close();

    // then
    Awaitility.await("subscription is unregistered")
        .untilAsserted(
            () -> assertThat(atomixCluster.getEventService().getSubscriptions("cancel")).isEmpty());
  }

  @Test
  void shouldCloseAllJobAvailableSubscriptionsOnClose() {
    // given
    client.subscribeJobAvailableNotification("foo", new Object(), ignored -> {});
    client.subscribeJobAvailableNotification("bar", new Object(), ignored -> {});
    Awaitility.await("both subscriptions are registered")
        .untilAsserted(
            () -> {
              assertThat(atomixCluster.getEventService().getSubscriptions("foo")).isNotEmpty();
              assertThat(atomixCluster.getEventService().getSubscriptions("bar")).isNotEmpty();
            });

    // when
    client.close();

    // then — every subscription is closed, not just the most recently registered one
    Awaitility.await("both subscriptions are unregistered")
        .untilAsserted(
            () -> {
              assertThat(atomixCluster.getEventService().getSubscriptions("foo")).isEmpty();
              assertThat(atomixCluster.getEventService().getSubscriptions("bar")).isEmpty();
            });
  }

  @Test
  public void shouldThrowCorrectErrorForInactivePartitionAndNoLeaderRequest() {
    // given
    final var partitionId = 1;
    final var request = new TestCommand(1, (topologyManager, partitionGroup) -> partitionId);

    // when
    broker.updateInfo(info -> info.setInactiveForPartition(partitionId));
    topologyManager.event(new ClusterMembershipEvent(Type.METADATA_CHANGED, broker.member()));
    Awaitility.await("Partition is inactive.")
        .untilAsserted(
            () ->
                assertThat(topologyManager.getTopology().getInactiveNodesForPartition(1))
                    .isNotEmpty());

    // then
    assertThatCode(() -> client.sendRequest(request).join())
        .isInstanceOf(CompletionException.class)
        .hasMessageContaining("The partition " + partitionId + " is currently INACTIVE");
  }

  @Test
  public void shouldRejectRequestWhenPartitionIsInRecoveryMode() {
    // given -- the only replica of partition 1 is inactive and flagged as RECOVERING in the
    // cluster configuration
    final var partitionId = 1;
    final var request = new TestCommand(1, (topologyManager, partitionGroup) -> partitionId);
    makeBrokerRecoverForPartition(partitionId);

    // then -- a request that is not recovery-routable fails fast with a dedicated error instead
    // of timing out against a leaderless partition
    assertThatCode(() -> client.sendRequest(request).join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(PartitionInRecoveryException.class)
        .hasMessageContaining("recovery mode");
  }

  @Test
  public void shouldRouteRecoveryRoutableRequestToRecoveringNode() {
    // given
    final var partitionId = 1;
    final var request =
        new TestCommand(1L) {
          @Override
          public boolean shouldRouteToRecovery() {
            return true;
          }
        };
    request.setPartitionId(partitionId);
    registerSuccessResponse(broker);
    makeBrokerRecoverForPartition(partitionId);

    // when
    final var response = client.sendRequest(request).join();

    // then
    assertThat(response.isResponse()).isTrue();
  }

  private void makeBrokerRecoverForPartition(final int partitionId) {
    topologyManager.onClusterConfigurationUpdated(
        topologyManager
            .getClusterConfiguration()
            .updatePartitionGroupConfig(
                CurrentClusterConfiguration.DEFAULT_GROUP,
                group ->
                    group.updateMember(
                        broker.member().id(), member -> member.setMode(Mode.RECOVERING))));

    broker.updateInfo(info -> info.setInactiveForPartition(partitionId));
    topologyManager.event(new ClusterMembershipEvent(Type.METADATA_CHANGED, broker.member()));
    Awaitility.await("Partition is inactive.")
        .untilAsserted(
            () ->
                assertThat(topologyManager.getTopology().getInactiveNodesForPartition(partitionId))
                    .isNotEmpty());
  }

  @Test
  public void shouldSendRequestToLeaderIfSomePartitionReplicasInactive() {
    // given
    final var partitionId = 1;
    final var leaderBrokerId = 2;
    final var request = new TestCommand(1, (topologyManager, partitionGroup) -> partitionId);

    // when
    broker.updateInfo(info -> info.setInactiveForPartition(partitionId));
    topologyManager.event(new ClusterMembershipEvent(Type.METADATA_CHANGED, broker.member()));

    Awaitility.await("Partition " + partitionId + " is inactive.")
        .untilAsserted(
            () ->
                assertThat(topologyManager.getTopology().getInactiveNodesForPartition(1))
                    .isNotEmpty());

    final BrokerResponse<?> response;
    try (final var otherBroker =
        new StubBroker(leaderBrokerId)
            .start()
            .updateInfo(info -> info.setLeaderForPartition(partitionId, 1))) {
      registerSuccessResponse(otherBroker);

      topologyManager.event(
          new ClusterMembershipEvent(Type.METADATA_CHANGED, otherBroker.member()));
      Awaitility.await("Broker " + leaderBrokerId + " is leader.")
          .untilAsserted(
              () ->
                  assertThat(topologyManager.getTopology().getLeaderForPartition(1))
                      .isEqualTo(BrokerMemberId.from(leaderBrokerId)));

      response = client.sendRequest(request).join();
    }

    // then
    assertThat(response.isResponse()).isTrue();
  }

  private void registerSuccessResponse(final StubBroker broker) {
    broker
        .onExecuteCommandRequest(TestCommand.VALUE_TYPE, TestCommand.INTENT)
        .respondWith()
        .event()
        .intent(TestCommand.INTENT)
        .key(ExecuteCommandRequest::key)
        .value()
        .allOf(ExecuteCommandRequest::getCommand)
        .done()
        .register();
  }

  private void registerError(final StubBroker broker, final ErrorCode code, final String data) {
    broker
        .onExecuteCommandRequest(TestCommand.VALUE_TYPE, TestCommand.INTENT)
        .respondWithError()
        .errorCode(code)
        .errorData(data)
        .register();
  }

  private static class TestCommand extends BrokerExecuteCommand<UnifiedRecordValue> {
    private static final ValueType VALUE_TYPE = ValueType.JOB;
    private static final Intent INTENT = JobIntent.YIELD;

    private final UnifiedRecordValue record;
    private final long key;
    private final RequestDispatchStrategy dispatchStrategy;

    private TestCommand() {
      this(new UnifiedRecordValue(10));
    }

    private TestCommand(final long key) {
      this(new UnifiedRecordValue(10), key);
    }

    private TestCommand(final long key, final RequestDispatchStrategy dispatchStrategy) {
      this(new UnifiedRecordValue(10), key, dispatchStrategy);
    }

    private TestCommand(final UnifiedRecordValue record) {
      this(record, Protocol.encodePartitionId(1, 1));
    }

    private TestCommand(final UnifiedRecordValue record, final long key) {
      this(record, key, null);
    }

    private TestCommand(
        final UnifiedRecordValue record,
        final long key,
        final RequestDispatchStrategy dispatchStrategy) {
      this(record, key, dispatchStrategy, true);
    }

    private TestCommand(
        final UnifiedRecordValue record,
        final long key,
        final RequestDispatchStrategy dispatchStrategy,
        final boolean stampDefaultPartitionGroup) {
      super(VALUE_TYPE, INTENT);
      this.record = record;
      this.key = key;
      this.dispatchStrategy = dispatchStrategy;
      if (stampDefaultPartitionGroup) {
        setPartitionGroup(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
      }
    }

    private static TestCommand withUnsetPartitionGroup() {
      return new TestCommand(
          new UnifiedRecordValue(10), Protocol.encodePartitionId(1, 1), null, false);
    }

    @Override
    public long getKey() {
      return key;
    }

    @Override
    public BufferWriter getRequestWriter() {
      return record;
    }

    @Override
    protected UnifiedRecordValue toResponseDto(final DirectBuffer buffer) {
      final var response = new UnifiedRecordValue(10);
      response.wrap(buffer);
      return response;
    }

    @Override
    public Optional<RequestDispatchStrategy> requestDispatchStrategy() {
      return Optional.ofNullable(dispatchStrategy);
    }
  }

  @Nested
  final class RoutingTest {
    @Test
    void shouldRouteToLeaderOfRequestedPartition() {
      // given - a second broker (1), which will respond successfully, and broker 0 which will
      // respond
      // with an error, we expect to get a successful response
      // the request is routed to partition 1 first through the default round robin strategy
      final var request = new TestCommand();
      final BrokerResponse<?> response;
      broker.updateInfo(info -> info.setFollowerForPartition(1));
      registerError(broker, ErrorCode.INTERNAL_ERROR, "test");

      try (final var otherBroker =
          new StubBroker(1).start().updateInfo(info -> info.setLeaderForPartition(1, 1))) {
        registerSuccessResponse(otherBroker);

        topologyManager.event(new ClusterMembershipEvent(Type.METADATA_CHANGED, broker.member()));
        topologyManager.event(new ClusterMembershipEvent(Type.MEMBER_ADDED, otherBroker.member()));
        Awaitility.await("Topology is updated")
            .untilAsserted(
                () ->
                    assertThat(topologyManager.getTopology().getLeaderForPartition(1))
                        .isEqualTo(ONE));

        // when
        response = client.sendRequest(request).join();
      }

      // then
      assertThat(response.isResponse()).isTrue();
    }

    @Test
    void shouldRouteRequestBasedOnPartitionId() {
      // given - a second broker (1), which respond successfully for partition 2
      final BrokerResponse<?> response;
      final var request = new TestCommand(1L);
      request.setPartitionId(2);

      try (final var otherBroker = new StubBroker(1, 2).start()) {
        registerSuccessResponse(otherBroker);
        final var updatedClusterConfiguration =
            topologyManager
                .getClusterConfiguration()
                .updateGlobalConfiguration(
                    globalConfig ->
                        globalConfig.addMember(
                            otherBroker.member().id(), BrokerState.initializeAsActive()))
                .updatePartitionGroupConfig(
                    CurrentClusterConfiguration.DEFAULT_GROUP,
                    group ->
                        group.addMember(
                            otherBroker.member().id(),
                            BrokerPartitionState.initialize(
                                Map.of(2, PartitionState.active(2, null)))));
        topologyManager.onClusterConfigurationUpdated(updatedClusterConfiguration);
        topologyManager.event(new ClusterMembershipEvent(Type.MEMBER_ADDED, otherBroker.member()));
        Awaitility.await("Topology is updated")
            .untilAsserted(
                () ->
                    assertThat(topologyManager.getTopology().getLeaderForPartition(2))
                        .isEqualTo(ONE));

        // when
        response = client.sendRequest(request).join();
      }

      // then
      assertThat(response.isResponse()).isTrue();
    }

    @Test
    void shouldRouteRequestBasedOnDispatchStrategy() {
      // given - a second broker (1), which respond successfully for partition 2
      final BrokerResponse<?> response;
      final var request = new TestCommand(1L, (ignored, partitionGroup) -> 2);

      try (final var otherBroker = new StubBroker(1, 2).start()) {
        registerSuccessResponse(otherBroker);
        topologyManager.event(new ClusterMembershipEvent(Type.MEMBER_ADDED, otherBroker.member()));
        Awaitility.await("Topology is updated")
            .untilAsserted(
                () ->
                    assertThat(topologyManager.getTopology().getLeaderForPartition(2))
                        .isEqualTo(ONE));

        // when
        response = client.sendRequest(request).join();
      }

      // then
      assertThat(response.isResponse()).isTrue();
    }

    @Test
    void shouldRouteToDeploymentPartitionAsFallback() {
      // given - a dispatch strategy which returns "null"
      final BrokerResponse<?> response;
      final var request =
          new TestCommand(1L, (ignored, partitionGroup) -> BrokerClusterState.PARTITION_ID_NULL);
      registerSuccessResponse(broker);

      // when
      response = client.sendRequest(request).join();

      // then
      assertThat(response.isResponse()).isTrue();
    }
  }
}
