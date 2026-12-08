/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.zeebe.gateway.impl.configuration.ConfigurationDefaults.DEFAULT_NOTIFICATION_BATCH_WINDOW;
import static io.camunda.zeebe.test.util.TestUtil.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerRejectionException;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.dto.BrokerError;
import io.camunda.zeebe.broker.client.api.dto.BrokerErrorResponse;
import io.camunda.zeebe.broker.client.api.dto.BrokerRejection;
import io.camunda.zeebe.broker.client.api.dto.BrokerRejectionResponse;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.gateway.Gateway;
import io.camunda.zeebe.gateway.RequestMapper;
import io.camunda.zeebe.gateway.ResponseMapper;
import io.camunda.zeebe.gateway.api.job.ActivateJobsStub;
import io.camunda.zeebe.gateway.api.job.FailJobStub;
import io.camunda.zeebe.gateway.api.util.StubbedBrokerClient;
import io.camunda.zeebe.gateway.api.util.StubbedBrokerClient.RequestHandler;
import io.camunda.zeebe.gateway.grpc.ServerStreamObserver;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerFailJobRequest;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsFactory;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivateJobsRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivateJobsResponse;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivatedJob;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.job.JobBatchRecord;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.clock.ControlledActorClock;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.util.Either;
import io.grpc.Status.Code;
import io.grpc.StatusException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.springframework.util.unit.DataSize;

final class LongPollingActivateJobsTest {

  private static final String TYPE = "test";

  private static final long LONG_POLLING_TIMEOUT = 5000;
  private static final long PROBE_TIMEOUT = 20000;
  private static final int FAILED_RESPONSE_THRESHOLD = 3;
  private static final int MAX_JOBS_TO_ACTIVATE = 2;
  private static final long MAX_MESSAGE_SIZE = DataSize.ofMegabytes(4).toBytes();
  private final ControlledActorClock actorClock = new ControlledActorClock();

  @RegisterExtension
  final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(actorClock);

  private LongPollingActivateJobsHandler<ActivateJobsResponse> handler;
  private ActorControl handlerActor;
  private ActivateJobsStub activateJobsStub;
  private FailJobStub failJobStub;
  private int partitionsCount;
  private final StubbedBrokerClient brokerClient = new StubbedBrokerClient();
  private final AtomicLong requestIdGenerator = new AtomicLong(1);

  @BeforeEach
  void setup() {
    handler =
        LongPollingActivateJobsHandler.<ActivateJobsResponse>newBuilder()
            .setBrokerClient(brokerClient)
            .setMaxMessageSize(MAX_MESSAGE_SIZE)
            .setLongPollingTimeout(LONG_POLLING_TIMEOUT)
            .setProbeTimeoutMillis(PROBE_TIMEOUT)
            .setMinEmptyResponses(FAILED_RESPONSE_THRESHOLD)
            .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
            .setResourceExhaustedExceptionProvider(Gateway.RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
            .setRequestCanceledExceptionProvider(Gateway.REQUEST_CANCELED_EXCEPTION_PROVIDER)
            .setMetricsFactory(LongPollingMetricsFactory.noop())
            .build();
    handlerActor = submitActorToActivateJobs(handler);

    activateJobsStub = spy(new ActivateJobsStub());
    activateJobsStub.registerWith(brokerClient);
    activateJobsStub.addAvailableJobs(TYPE, 0);

    failJobStub = spy(new FailJobStub());
    failJobStub.registerWith(brokerClient);

    partitionsCount = brokerClient.getTopologyManager().getTopology().getPartitionsCount();
  }

  @Test
  void shouldBlockRequestsWhenResponseHasNoJobs() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        getLongPollingActivateJobsRequest();

    // when
    handler.internalActivateJobsRetry(request);

    // then
    waitUntil(request::hasScheduledTimer);
    verify(request.getResponseObserver(), times(0)).onCompleted();
  }

  @Test
  void shouldUnblockRequestWhenJobsAvailable() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        getLongPollingActivateJobsRequest();

    handler.internalActivateJobsRetry(request);

    // when
    waitUntil(request::hasScheduledTimer);
    activateJobsStub.addAvailableJobs(TYPE, 1);
    verify(request.getResponseObserver(), times(0)).onCompleted();
    brokerClient.notifyJobsAvailable(TYPE);
    Awaitility.await().until(request::isCompleted);

    // then
    verify(request.getResponseObserver(), times(1)).onNext(any());
    verify(request.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldBlockOnlyAfterForwardingUntilThreshold() throws Exception {
    // when
    final int amount = FAILED_RESPONSE_THRESHOLD;
    activateJobsAndWaitUntilBlocked(amount);

    // then
    verify(activateJobsStub, times(amount * partitionsCount)).handle(any());
  }

  @Test
  void shouldBlockImmediatelyAfterThreshold() throws Exception {
    // given
    final int amount = FAILED_RESPONSE_THRESHOLD;
    activateJobsAndWaitUntilBlocked(amount);

    // when
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        getLongPollingActivateJobsRequest();
    handler.internalActivateJobsRetry(request);
    waitUntil(request::hasScheduledTimer);

    // then
    verify(activateJobsStub, times(amount * partitionsCount)).handle(any());
  }

  @Test
  void shouldUnblockOneRequestPerNotificationAndCascade() throws Exception {
    // given
    final int amount = FAILED_RESPONSE_THRESHOLD;
    activateJobsAndWaitUntilBlocked(amount);
    final int firstRound = amount * partitionsCount;

    verify(activateJobsStub, times(firstRound)).handle(any());

    // when
    activateJobsStub.addAvailableJobs(TYPE, 1);
    brokerClient.notifyJobsAvailable(TYPE);

    // then

    // the notification wakes one request, which activates jobs on all partitions
    final int invTriggeredByNotification = partitionsCount;
    // that request finds jobs and cascades to the next, which finds nothing and stops
    final int invTriggeredByCascade = partitionsCount;
    verify(
            activateJobsStub,
            timeout(2000).times(firstRound + invTriggeredByNotification + invTriggeredByCascade))
        .handle(any());
  }

  @Test
  void shouldHandleFirstNotificationImmediately() throws Exception {
    // given
    actorClock.pinCurrentTime();
    activateJobsAndWaitUntilBlocked(FAILED_RESPONSE_THRESHOLD);
    final int firstRound = FAILED_RESPONSE_THRESHOLD * partitionsCount;

    // when
    brokerClient.notifyJobsAvailable(TYPE);

    // then — one request is woken up without the throttle window elapsing
    verify(activateJobsStub, timeout(2000).times(firstRound + partitionsCount)).handle(any());
  }

  @Test
  void shouldNotDelayJobTypeBecauseAnotherJobTypeIsThrottled() throws Exception {
    // given — type-b handled a notification without finding jobs, so it is inside its window
    actorClock.pinCurrentTime();
    activateJobsStub.addAvailableJobs("type-b", 0);
    final var requestB = getLongPollingActivateJobsRequest("type-b");
    handler.internalActivateJobsRetry(requestB);
    waitUntil(requestB::hasScheduledTimer);
    brokerClient.notifyJobsAvailable("type-b");
    verify(activateJobsStub, timeout(2000).times(2 * partitionsCount)).handle(any());

    activateJobsStub.addAvailableJobs("type-c", 0);
    final var requestC = getLongPollingActivateJobsRequest("type-c");
    handler.internalActivateJobsRetry(requestC);
    waitUntil(requestC::hasScheduledTimer);
    activateJobsStub.addAvailableJobs("type-b", 10);
    activateJobsStub.addAvailableJobs("type-c", 10);

    // when
    brokerClient.notifyJobsAvailable("type-b");
    brokerClient.notifyJobsAvailable("type-c");

    // then — type-c, which was never notified before, is woken up without the clock moving
    Awaitility.await().until(requestC::isCompleted);

    // and — type-b is still throttled
    awaitHandlerActor();
    Awaitility.await().during(Duration.ofMillis(300)).until(() -> !requestB.isCompleted());
  }

  @Test
  void shouldHandleOtherJobTypesAndLaterNotificationsWhenHandlingOneFails() {
    // given — pending requests for two job types; handling the first notification of one fails
    actorClock.pinCurrentTime();
    final var failingRequestA = spy(getLongPollingActivateJobsRequest("type-a"));
    final var requestA = getLongPollingActivateJobsRequest("type-a");
    final var requestB = getLongPollingActivateJobsRequest("type-b");
    handler.internalActivateJobsRetry(failingRequestA);
    handler.internalActivateJobsRetry(requestA);
    handler.internalActivateJobsRetry(requestB);
    waitUntil(failingRequestA::hasScheduledTimer);
    waitUntil(requestA::hasScheduledTimer);
    waitUntil(requestB::hasScheduledTimer);
    activateJobsStub.addAvailableJobs("type-a", 1);
    activateJobsStub.addAvailableJobs("type-b", 1);
    doThrow(new RuntimeException("expected")).doCallRealMethod().when(failingRequestA).isOpen();

    // when
    brokerClient.notifyJobsAvailable("type-a");
    brokerClient.notifyJobsAvailable("type-b");

    // then — the failure did not prevent the other job type from being handled
    Awaitility.await().until(requestB::isCompleted);

    // when — a later notification of the failed job type arrives
    brokerClient.notifyJobsAvailable("type-a");
    awaitHandlerActor();
    actorClock.addTime(DEFAULT_NOTIFICATION_BATCH_WINDOW);

    // then — it is still handled
    Awaitility.await().until(requestA::isCompleted);
  }

  @Test
  void shouldHandleEachNotificationWhenBatchWindowIsZero() throws Exception {
    // given
    final var unbatchedBrokerClient = new StubbedBrokerClient();
    final var stub = spy(new ActivateJobsStub());
    stub.registerWith(unbatchedBrokerClient);
    stub.addAvailableJobs(TYPE, 0);
    final var unbatchedHandler =
        LongPollingActivateJobsHandler.<ActivateJobsResponse>newBuilder()
            .setBrokerClient(unbatchedBrokerClient)
            .setMaxMessageSize(MAX_MESSAGE_SIZE)
            .setLongPollingTimeout(LONG_POLLING_TIMEOUT)
            .setProbeTimeoutMillis(PROBE_TIMEOUT)
            .setMinEmptyResponses(FAILED_RESPONSE_THRESHOLD)
            .setNotificationBatchWindow(Duration.ZERO)
            .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
            .setResourceExhaustedExceptionProvider(Gateway.RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
            .setRequestCanceledExceptionProvider(Gateway.REQUEST_CANCELED_EXCEPTION_PROVIDER)
            .setMetricsFactory(LongPollingMetricsFactory.noop())
            .build();
    submitActorToActivateJobs(unbatchedHandler);

    for (int i = 0; i < FAILED_RESPONSE_THRESHOLD; i++) {
      final var request = getLongPollingActivateJobsRequest();
      unbatchedHandler.internalActivateJobsRetry(request);
      waitUntil(request::hasScheduledTimer);
    }
    final int firstRound = FAILED_RESPONSE_THRESHOLD * partitionsCount;

    actorClock.pinCurrentTime();

    for (int notification = 1; notification <= 3; notification++) {
      // when
      unbatchedBrokerClient.notifyJobsAvailable(TYPE);

      // then — every notification wakes up a request, without the clock moving
      verify(stub, timeout(2000).times(firstRound + notification * partitionsCount)).handle(any());
      awaitNoActiveRequests(unbatchedHandler);
    }
  }

  @Test
  void shouldHandleOncePerWindowWhileNotificationsKeepArriving() throws Exception {
    // given — a first notification was handled immediately
    actorClock.pinCurrentTime();
    activateJobsAndWaitUntilBlocked(FAILED_RESPONSE_THRESHOLD);
    int expectedInvocations = FAILED_RESPONSE_THRESHOLD * partitionsCount + partitionsCount;
    brokerClient.notifyJobsAvailable(TYPE);
    verify(activateJobsStub, timeout(2000).times(expectedInvocations)).handle(any());
    awaitNoActiveRequests(handler);

    for (int window = 0; window < 3; window++) {
      // when — notifications keep arriving in every window
      brokerClient.notifyJobsAvailable(TYPE);
      brokerClient.notifyJobsAvailable(TYPE);
      awaitHandlerActor();

      // then — nothing is woken up while the job type is throttled
      verify(activateJobsStub, after(300).times(expectedInvocations)).handle(any());

      // when — the window elapses
      actorClock.addTime(DEFAULT_NOTIFICATION_BATCH_WINDOW);

      // then — the throttled notifications wake up a single request
      expectedInvocations += partitionsCount;
      awaitInvocationsSettledAt(expectedInvocations);
      awaitNoActiveRequests(handler);
    }
  }

  @Test
  void shouldHandleNotificationAfterActorClockMovedBackwards() throws Exception {
    // given — a throttled notification was handled while the clock was advanced
    actorClock.pinCurrentTime();
    final var pinnedTime = actorClock.getCurrentTime();
    final var requests = activateJobsAndWaitUntilBlocked(FAILED_RESPONSE_THRESHOLD);
    final int firstRound = FAILED_RESPONSE_THRESHOLD * partitionsCount;
    brokerClient.notifyJobsAvailable(TYPE);
    verify(activateJobsStub, timeout(2000).times(firstRound + partitionsCount)).handle(any());
    awaitNoActiveRequests(handler);
    brokerClient.notifyJobsAvailable(TYPE);
    awaitHandlerActor();
    // stay below the long polling and probe timeouts: their timers would time out the blocked
    // requests, dropping the throttled job type state, or wake up extra requests
    actorClock.addTime(Duration.ofSeconds(1));
    awaitInvocationsSettledAt(firstRound + 2 * partitionsCount);
    awaitNoActiveRequests(handler);

    // when — the clock moves backwards, and jobs become available
    actorClock.setCurrentTime(pinnedTime);
    // the clock only exposes the new time once an actor thread updated it
    Awaitility.await().until(() -> actorClock.getCurrentTime().equals(pinnedTime));
    awaitHandlerActor();
    activateJobsStub.addAvailableJobs(TYPE, 1);
    brokerClient.notifyJobsAvailable(TYPE);

    // then — the notification is not throttled, as the pinned clock would never end the window
    Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> requests.stream().anyMatch(r -> r.isCompleted() && !r.isTimedOut()));
  }

  @Test
  void shouldCleanUpJobTypeStateWhenAllPendingRequestsCancelled() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request1 =
        getLongPollingActivateJobsRequest();
    final InflightActivateJobsRequest<ActivateJobsResponse> request2 =
        getLongPollingActivateJobsRequest();

    handler.internalActivateJobsRetry(request1);
    handler.internalActivateJobsRetry(request2);
    waitUntil(request1::hasScheduledTimer);
    waitUntil(request2::hasScheduledTimer);

    // when — all workers disconnect, then a notification arrives
    doReturn(true).when(request1.getResponseObserver()).isCancelled();
    doReturn(true).when(request2.getResponseObserver()).isCancelled();
    brokerClient.notifyJobsAvailable(TYPE);

    // then — a new request for the same type should still work
    activateJobsStub.addAvailableJobs(TYPE, 1);
    final InflightActivateJobsRequest<ActivateJobsResponse> freshRequest =
        getLongPollingActivateJobsRequest();
    handler.internalActivateJobsRetry(freshRequest);
    Awaitility.await().until(freshRequest::isCompleted);

    verify(freshRequest.getResponseObserver(), times(1)).onNext(any());
    verify(freshRequest.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldCompleteAfterRequestTimeout() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> longPollingRequest =
        getLongPollingActivateJobsRequest();

    // when
    handler.internalActivateJobsRetry(longPollingRequest);
    waitUntil(longPollingRequest::hasScheduledTimer);
    actorClock.addTime(Duration.ofMillis(LONG_POLLING_TIMEOUT));
    waitUntil(longPollingRequest::isTimedOut);

    // then
    verify(longPollingRequest.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldCompleteFollowingRequestsAfterTimeout() {
    // given
    final List<InflightActivateJobsRequest<ActivateJobsResponse>> requests =
        activateJobsAndWaitUntilBlocked(FAILED_RESPONSE_THRESHOLD);
    actorClock.addTime(Duration.ofMillis(LONG_POLLING_TIMEOUT));
    requests.forEach(request -> waitUntil(request::isTimedOut));

    // when
    final InflightActivateJobsRequest<ActivateJobsResponse> successRequest =
        getLongPollingActivateJobsRequest();
    activateJobsStub.addAvailableJobs(TYPE, 1);
    brokerClient.notifyJobsAvailable(TYPE);
    handler.internalActivateJobsRetry(successRequest);
    Awaitility.await().until(successRequest::isCompleted);

    // then
    verify(successRequest.getResponseObserver(), times(1)).onNext(any());
    verify(successRequest.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldNotBlockOtherJobTypes() {
    // given
    final String otherType = "other-type";
    activateJobsStub.addAvailableJobs(otherType, 2);
    activateJobsAndWaitUntilBlocked(FAILED_RESPONSE_THRESHOLD);

    // when
    final InflightActivateJobsRequest<ActivateJobsResponse> otherRequest =
        getLongPollingActivateJobsRequest(otherType);
    handler.internalActivateJobsRetry(otherRequest);
    Awaitility.await().until(otherRequest::isCompleted);

    // then
    verify(otherRequest.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldProbeIfNoNotificationReceived() throws Exception {
    // given
    final long probeTimeout = 2000;
    handler =
        LongPollingActivateJobsHandler.<ActivateJobsResponse>newBuilder()
            .setBrokerClient(brokerClient)
            .setMaxMessageSize(MAX_MESSAGE_SIZE)
            .setLongPollingTimeout(20000)
            .setProbeTimeoutMillis(probeTimeout)
            .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
            .setResourceExhaustedExceptionProvider(Gateway.RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
            .setRequestCanceledExceptionProvider(Gateway.REQUEST_CANCELED_EXCEPTION_PROVIDER)
            .setMetricsFactory(LongPollingMetricsFactory.noop())
            .build();
    submitActorToActivateJobs(handler);

    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        getLongPollingActivateJobsRequest();
    handler.internalActivateJobsRetry(request);
    waitUntil(request::hasScheduledTimer);

    // when
    actorClock.addTime(Duration.ofMillis(probeTimeout));

    // then
    verify(activateJobsStub, timeout(2000).times(2 * partitionsCount)).handle(any());
  }

  @Test
  void shouldProbeNextRequestWhenBlockedRequestsTimedOut() throws Exception {
    // given
    final long longPollingTimeout = 2000;
    final long probeTimeout = 20000;
    handler =
        LongPollingActivateJobsHandler.<ActivateJobsResponse>newBuilder()
            .setBrokerClient(brokerClient)
            .setMaxMessageSize(MAX_MESSAGE_SIZE)
            .setLongPollingTimeout(longPollingTimeout)
            .setProbeTimeoutMillis(probeTimeout)
            .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
            .setResourceExhaustedExceptionProvider(Gateway.RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
            .setRequestCanceledExceptionProvider(Gateway.REQUEST_CANCELED_EXCEPTION_PROVIDER)
            .setMetricsFactory(LongPollingMetricsFactory.noop())
            .build();
    submitActorToActivateJobs(handler);

    final int threshold = FAILED_RESPONSE_THRESHOLD;
    final List<InflightActivateJobsRequest<ActivateJobsResponse>> requests =
        activateJobsAndWaitUntilBlocked(threshold);

    actorClock.addTime(Duration.ofMillis(longPollingTimeout));
    requests.forEach(
        request -> verify(request.getResponseObserver(), timeout(1000).times(1)).onCompleted());

    // when
    actorClock.addTime(Duration.ofMillis(probeTimeout));
    Thread.sleep(100); // Give some time for the periodic probe to execute
    activateJobsAndWaitUntilBlocked(1);

    // then
    final int totalRequests = threshold + 1;
    verify(activateJobsStub, timeout(1000).times(totalRequests * partitionsCount)).handle(any());
  }

  @Test
  void shouldUseRequestSpecificTimeout() {
    final int requestTimeout = 1000;
    final ActivateJobsRequest request =
        ActivateJobsRequest.newBuilder()
            .setType(TYPE)
            .setMaxJobsToActivate(1)
            .setRequestTimeout(requestTimeout)
            .build();
    final InflightActivateJobsRequest<ActivateJobsResponse> longPollingRequest =
        toInflightActivateJobsRequest(request);

    handler.internalActivateJobsRetry(longPollingRequest);
    waitUntil(longPollingRequest::hasScheduledTimer);
    actorClock.addTime(Duration.ofMillis(requestTimeout));
    waitUntil(longPollingRequest::isTimedOut);

    // then
    verify(longPollingRequest.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldUseLargeRequestTimeout() {
    // given
    final long requestTimeout = 50000;
    final InflightActivateJobsRequest<ActivateJobsResponse> shortRequest =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(1)
                .setRequestTimeout(requestTimeout)
                .build());

    final long longTimeout = 100000;
    final InflightActivateJobsRequest<ActivateJobsResponse> longRequest =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(1)
                .setRequestTimeout(longTimeout)
                .build());

    handler.internalActivateJobsRetry(shortRequest);
    handler.internalActivateJobsRetry(longRequest);
    waitUntil(shortRequest::hasScheduledTimer);
    waitUntil(longRequest::hasScheduledTimer);

    // when
    actorClock.addTime(Duration.ofMillis(requestTimeout));
    waitUntil(shortRequest::isTimedOut);
    activateJobsStub.addAvailableJobs(TYPE, 2);
    brokerClient.notifyJobsAvailable(TYPE);
    Awaitility.await().until(longRequest::isCompleted);

    // then
    assertThat(longRequest.isTimedOut()).isFalse();
    verify(longRequest.getResponseObserver(), times(1)).onNext(any());
    verify(longRequest.getResponseObserver(), times(1)).onCompleted();
  }

  @Test
  void shouldNotBlockWhenNegativeTimeout() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(1)
                .setRequestTimeout(-1)
                .build());

    // when
    handler.internalActivateJobsRetry(request);
    Awaitility.await().until(request::isCompleted);

    // then
    verify(request.getResponseObserver(), times(1)).onCompleted();
    assertThat(request.hasScheduledTimer()).isFalse();
    assertThat(request.isTimedOut()).isFalse();
  }

  @Test
  void
      shouldRepeatActivateJobsRequestAgainstBrokersIfNewJobsArriveWhileIteratingThroughBrokersTheFirstTime() {
    // given

    // a request with timeout
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(15)
                .setRequestTimeout(500)
                .build());

    /* and a request handler that simulates the following:
        - on the first round no broker has any jobs
        - about midway through iterating the brokers one of the brokers that has already been visited reports new jobs being available
        - these jobs are available, when the brokers are asked a second time
    */
    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        new RequestHandler<BrokerActivateJobsRequest, BrokerResponse<JobBatchRecord>>() {
          private final ActivateJobsStub noJobsAvailableStub = new ActivateJobsStub();
          private final ActivateJobsStub jobsAvailableStub = new ActivateJobsStub();
          private final Map<Integer, Integer> requestsPerPartitionCount = new HashMap<>();

          {
            jobsAvailableStub.addAvailableJobs(TYPE, 10);
          }

          @Override
          public BrokerResponse<JobBatchRecord> handle(final BrokerActivateJobsRequest request)
              throws Exception {
            final int partitionId = request.getPartitionId();

            final int requestsPerPartition =
                requestsPerPartitionCount.computeIfAbsent(partitionId, key -> 0);

            if (requestsPerPartition == 0) {
              requestsPerPartitionCount.put(partitionId, requestsPerPartition + 1);

              if (partitionId == 3) {
                brokerClient.notifyJobsAvailable(TYPE);
              }
              return noJobsAvailableStub.handle(request);
            } else {
              return jobsAvailableStub.handle(request);
            }
          }
        });
    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isCompleted);

    // then
    assertThat(request.isTimedOut()).isFalse();
    final ArgumentCaptor<ActivateJobsResponse> responseArgumentCaptor =
        ArgumentCaptor.forClass(ActivateJobsResponse.class);
    verify(request.getResponseObserver()).onNext(responseArgumentCaptor.capture());

    final ActivateJobsResponse response = responseArgumentCaptor.getValue();

    assertThat(response.getJobsList()).hasSize(10);
  }

  @Test
  void
      shouldReturnResourceExhaustedErrorIfNoJobsAvailableAndSomeBrokersReturnResourceExhaustionResponse() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(15)
                .setRequestTimeout(500)
                .build());

    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        new RequestHandler<BrokerActivateJobsRequest, BrokerResponse<?>>() {
          private final ActivateJobsStub noJobsAvailableStub = new ActivateJobsStub();

          @Override
          public BrokerResponse<?> handle(final BrokerActivateJobsRequest request)
              throws Exception {
            final int partitionId = request.getPartitionId();

            if (partitionId == 4) {
              return new BrokerErrorResponse<>(
                  new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure"));
            } else {
              return noJobsAvailableStub.handle(request);
            }
          }
        });
    // when
    handler.internalActivateJobsRetry(request);
    Awaitility.await().until(request::isAborted);

    // then
    final ArgumentCaptor<Throwable> throwableCaptor = ArgumentCaptor.forClass(Throwable.class);
    verify(request.getResponseObserver(), times(1)).onError(throwableCaptor.capture());
    verify(request.getResponseObserver(), never()).onNext(any());
    verify(request.getResponseObserver(), never()).onCompleted();

    assertThat(throwableCaptor.getValue()).isInstanceOf(StatusException.class);
    final StatusException exception = (StatusException) throwableCaptor.getValue();
    assertThat(exception.getStatus().getCode()).isEqualTo(Code.RESOURCE_EXHAUSTED);
  }

  @Test
  void shouldReturnJobsIfSomeBrokersHaveJobsWhileOthersReturnResourceExhaustionResponse() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(15)
                .setRequestTimeout(500)
                .build());

    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        new RequestHandler<BrokerActivateJobsRequest, BrokerResponse<?>>() {
          private final ActivateJobsStub jobsAvailableStub = new ActivateJobsStub();

          {
            jobsAvailableStub.addAvailableJobs(TYPE, 10);
          }

          @Override
          public BrokerResponse<?> handle(final BrokerActivateJobsRequest request)
              throws Exception {
            final int partitionId = request.getPartitionId();

            if (partitionId == 4) {
              return new BrokerErrorResponse<>(
                  new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure"));
            } else {
              return jobsAvailableStub.handle(request);
            }
          }
        });
    // when
    handler.internalActivateJobsRetry(request);

    waitUntil(request::isCompleted);

    // then
    assertThat(request.isTimedOut()).isFalse();
    final ArgumentCaptor<ActivateJobsResponse> responseArgumentCaptor =
        ArgumentCaptor.forClass(ActivateJobsResponse.class);
    verify(request.getResponseObserver()).onNext(responseArgumentCaptor.capture());

    final ActivateJobsResponse response = responseArgumentCaptor.getValue();

    assertThat(response.getJobsList()).hasSize(10);
  }

  @Test
  void shouldRepeatRequestOnlyOnce() throws Exception {
    // given
    // the first three requests activates jobs
    final var firstRequest = getLongPollingActivateJobsRequest();
    final var secondRequest = getLongPollingActivateJobsRequest();
    final var thirdRequest = getLongPollingActivateJobsRequest();
    // the last request does not activate any jobs
    final var fourthRequest = getLongPollingActivateJobsRequest();

    final var allRequestsSubmittedLatch = new CountDownLatch(1);
    registerCustomHandlerWithNotification(
        (r) -> {
          try {
            // ensure that all requests are submitted to
            // the actor jobs queue before executing those
            allRequestsSubmittedLatch.await();
          } catch (final InterruptedException e) {
            // ignore
          }
        });

    activateJobsStub.addAvailableJobs(TYPE, 3 * MAX_JOBS_TO_ACTIVATE);

    // when
    handler.internalActivateJobsRetry(firstRequest);
    handler.internalActivateJobsRetry(secondRequest);
    handler.internalActivateJobsRetry(thirdRequest);
    handler.internalActivateJobsRetry(fourthRequest);

    allRequestsSubmittedLatch.countDown();
    waitUntil(fourthRequest::hasScheduledTimer);
    actorClock.addTime(Duration.ofMillis(LONG_POLLING_TIMEOUT));
    waitUntil(fourthRequest::isTimedOut);

    // then
    assertThat(firstRequest.isCompleted()).isTrue();
    assertThat(secondRequest.isCompleted()).isTrue();
    assertThat(thirdRequest.isCompleted()).isTrue();

    verify(activateJobsStub, times(1)).handle(firstRequest.getRequest());
    verify(activateJobsStub, times(1)).handle(secondRequest.getRequest());
    verify(activateJobsStub, times(1)).handle(thirdRequest.getRequest());
    verify(activateJobsStub, times(partitionsCount * 2)).handle(fourthRequest.getRequest());
  }

  @Test
  void shouldCancelTimerOnResourceExhausted() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        getLongPollingActivateJobsRequest();

    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        new RequestHandler<BrokerActivateJobsRequest, BrokerResponse<?>>() {

          private int count = 0;

          /*
           * First execution of the request (count < partitionCount) -> don't activate jobs
           * Second execution of the request (count >= partitionCount) -> fail immediately
           */
          @Override
          public BrokerResponse<?> handle(final BrokerActivateJobsRequest request)
              throws Exception {
            if (count >= partitionsCount) {
              return new BrokerErrorResponse<>(
                  new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure"));
            }
            count += 1;
            return activateJobsStub.handle(request);
          }
        });
    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::hasScheduledTimer);
    brokerClient.notifyJobsAvailable(TYPE);
    Awaitility.await().until(request::isAborted);

    // then
    final ArgumentCaptor<Throwable> throwableCaptor = ArgumentCaptor.forClass(Throwable.class);
    verify(request.getResponseObserver(), times(1)).onError(throwableCaptor.capture());
    assertThat(throwableCaptor.getValue()).isInstanceOf(StatusException.class);

    assertThat(request.hasScheduledTimer()).isFalse();
  }

  @Test
  void shouldCancelTimerOnBrokerRejectionException() {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        getLongPollingActivateJobsRequest();

    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        new RequestHandler<BrokerActivateJobsRequest, BrokerResponse<?>>() {

          private int count = 0;

          /*
           * First execution of the request (count < partitionCount) -> don't activate jobs
           * Second execution of the request (count >= partitionCount) -> fail immediately
           */
          @Override
          public BrokerResponse<?> handle(final BrokerActivateJobsRequest request)
              throws Exception {
            if (count >= partitionsCount) {
              return new BrokerRejectionResponse<>(
                  new BrokerRejection(
                      Intent.UNKNOWN, 1, RejectionType.INVALID_ARGUMENT, "expected"));
            }
            count += 1;
            return activateJobsStub.handle(request);
          }
        });
    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::hasScheduledTimer);
    brokerClient.notifyJobsAvailable(TYPE);
    Awaitility.await().until(request::isAborted);

    // then
    final ArgumentCaptor<Throwable> throwableCaptor = ArgumentCaptor.forClass(Throwable.class);
    verify(request.getResponseObserver(), times(1)).onError(throwableCaptor.capture());
    assertThat(throwableCaptor.getValue()).isInstanceOf(BrokerRejectionException.class);

    assertThat(request.hasScheduledTimer()).isFalse();
  }

  @Test
  void shouldCompleteRequestImmediatelyDespiteNotification() throws Exception {
    // given
    final InflightActivateJobsRequest<ActivateJobsResponse> request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setRequestTimeout(-1)
                .setMaxJobsToActivate(1)
                .build());

    // notification fires on the first visited partition, which is random
    final var partitionVisits = new AtomicInteger();
    registerCustomHandlerWithNotification(
        (r) -> {
          if (partitionVisits.incrementAndGet() == 1) {
            brokerClient.notifyJobsAvailable(TYPE);
          }
        });

    // when
    handler.internalActivateJobsRetry(request);

    // then
    waitUntil(request::isCompleted);
    verify(activateJobsStub, times(partitionsCount)).handle(any());
  }

  @Test
  void shouldTimeOutRequestDespiteMultipleNotificationLoops() throws Exception {
    // given
    final var request = getLongPollingActivateJobsRequest();

    // notification fires on every visited partition, as the start partition is random; the request
    // must still time out while the notifications keep repeating the retry loop
    registerCustomHandlerWithNotification((r) -> brokerClient.notifyJobsAvailable(TYPE));

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::hasScheduledTimer);
    actorClock.addTime(Duration.ofMillis(LONG_POLLING_TIMEOUT));
    waitUntil(request::isTimedOut);

    // then
    verify(activateJobsStub, atLeast(partitionsCount)).handle(any());
  }

  @Test
  void shouldNotContinueWithNextPartitionIfResponseIsNotSend() throws Exception {
    // given
    final var request =
        spy(
            toInflightActivateJobsRequest(
                ActivateJobsRequest.newBuilder()
                    .setType(TYPE)
                    .setMaxJobsToActivate(3 * MAX_JOBS_TO_ACTIVATE)
                    .setRequestTimeout(500)
                    .build()));

    activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);

    final var responseNotSent = Either.right(false);
    doReturn(responseNotSent).when(request).tryToSendActivatedJobs(any());

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    verify(activateJobsStub, times(1)).handle(any());
  }

  @Test
  void shouldNotContinueWithNextPartitionIfResponseFailed() throws Exception {
    // given
    final var request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(3 * MAX_JOBS_TO_ACTIVATE)
                .setRequestTimeout(500)
                .build());

    activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);

    final var sendResponseException = new RuntimeException("foo");
    doThrow(sendResponseException).when(request.getResponseObserver()).onNext(any());

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    verify(activateJobsStub, times(1)).handle(any());
  }

  @Test
  void shouldMakeAllActivatedJobReactivatableWhenJobsAreNotSend() throws Exception {
    // given
    activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);
    final var request = spy(getLongPollingActivateJobsRequest());

    final var responseNotSent = Either.right(false);
    doReturn(responseNotSent).when(request).tryToSendActivatedJobs(any());

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    verify(request.getResponseObserver(), times(1)).onError(any());
    verify(failJobStub, times(MAX_JOBS_TO_ACTIVATE)).handle(any());
  }

  @Test
  void shouldMakeAllActivatedJobReactivatableWhenJobsAreNotSendDueException() throws Exception {
    // given
    activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);
    final var request = getLongPollingActivateJobsRequest();

    final var sendResponseException = new RuntimeException("foo");
    doThrow(sendResponseException).when(request.getResponseObserver()).onNext(any());

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    verify(request.getResponseObserver(), times(1)).onError(any());
    verify(failJobStub, times(MAX_JOBS_TO_ACTIVATE)).handle(any());
  }

  @Test
  void shouldOnlyMakeJobsReactivatableInCurrentIterationWhenJobsAreNotReturned() throws Exception {
    // given
    final var responseNotSent = Either.right(false);

    final var request =
        spy(
            toInflightActivateJobsRequest(
                ActivateJobsRequest.newBuilder()
                    .setType(TYPE)
                    .setMaxJobsToActivate(3 * MAX_JOBS_TO_ACTIVATE)
                    .setRequestTimeout(500)
                    .build()));

    // Stub up front on the test thread. Re-stubbing the spy from the actor thread races with the
    // test thread polling request::isAborted: Mockito's pending stubbing is per mock, not per
    // thread, so a concurrent isAborted() call can consume it (WrongTypeOfReturnValue).
    final var sendingFails = new AtomicBoolean();
    doAnswer(invocation -> sendingFails.get() ? responseNotSent : invocation.callRealMethod())
        .when(request)
        .tryToSendActivatedJobs(any());

    // visit-order based, as the start partition is random and the request may reach the
    // partitions in any order
    final var partitionVisits = new AtomicInteger();
    registerCustomHandlerWithNotification(
        (r) -> {
          if (partitionVisits.incrementAndGet() == 1) {
            activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);
          } else {
            activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);
            sendingFails.set(true);
          }
        });

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    verify(request.getResponseObserver(), times(1)).onNext(any());
    verify(activateJobsStub, times(2)).handle(request.getRequest());

    verify(request.getResponseObserver(), times(1)).onError(any());
    verify(failJobStub, times(MAX_JOBS_TO_ACTIVATE)).handle(any());
  }

  @Test
  void shouldOnlyMakeJobsReactivatableInCurrentIterationWhenJobsAreNotReturnedDueException()
      throws Exception {
    // given
    final var request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(3 * MAX_JOBS_TO_ACTIVATE)
                .setRequestTimeout(500)
                .build());

    final var responseObserver = request.getResponseObserver();
    final var sendResponseException = new RuntimeException("foo");

    // visit-order based, as the start partition is random and the request may reach the
    // partitions in any order
    final var partitionVisits = new AtomicInteger();
    registerCustomHandlerWithNotification(
        (r) -> {
          if (partitionVisits.incrementAndGet() == 1) {
            activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);
          } else {
            activateJobsStub.addAvailableJobs(TYPE, MAX_JOBS_TO_ACTIVATE);
            doThrow(sendResponseException).when(responseObserver).onNext(any());
          }
        });

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    verify(responseObserver, times(2)).onNext(any());
    verify(activateJobsStub, times(2)).handle(request.getRequest());

    verify(responseObserver, times(1)).onError(any());
    verify(failJobStub, times(MAX_JOBS_TO_ACTIVATE)).handle(any());
  }

  @Test
  void shouldPassLeaseTokenWhenGivingBackJobsOfAlreadyEndedRequest() throws Exception {
    // given
    final var leaseToken = "lease-token";
    final var activatedJobKey = new AtomicLong();
    activateJobsStub.addAvailableJobs(TYPE, 1);
    final var request = getLongPollingActivateJobsRequest();

    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        (final BrokerActivateJobsRequest brokerRequest) -> {
          final var brokerResponse = activateJobsStub.handle(brokerRequest);
          brokerResponse.getResponse().jobs().forEach(job -> job.setJobLeaseToken(leaseToken));
          activatedJobKey.set(brokerResponse.getResponse().jobKeys().iterator().next().getValue());
          // the long poll ends while the broker is still activating the jobs
          request.timeout();
          return brokerResponse;
        });

    // when
    handler.internalActivateJobsRetry(request);

    // then
    verify(failJobStub, timeout(5000)).handle(any());
    final var failRequest =
        brokerClient.getBrokerRequests().stream()
            .filter(BrokerFailJobRequest.class::isInstance)
            .map(BrokerFailJobRequest.class::cast)
            .findFirst()
            .orElseThrow();
    assertThat(failRequest.getKey()).isEqualTo(activatedJobKey.get());
    assertThat(failRequest.getRequestWriter().getJobLeaseToken())
        .describedAs(
            "giving back a leased job must carry its lease token, or the broker rejects it")
        .isEqualTo(leaseToken);
  }

  @Test
  void shouldSetCurrentRetriesAndNoBackoff() {
    // given
    final var activatedJobRef = new AtomicReference<ActivatedJob>();
    activateJobsStub.addAvailableJobs(TYPE, 1);
    final var grpcRequest =
        ActivateJobsRequest.newBuilder()
            .setType(TYPE)
            .setMaxJobsToActivate(MAX_JOBS_TO_ACTIVATE)
            .setRequestTimeout(500)
            .build();
    // requests must always carry a partition group before they are sent to the broker
    final var brokerRequest = RequestMapper.toActivateJobsRequest(grpcRequest);
    brokerRequest.setPartitionGroup(DEFAULT_PHYSICAL_TENANT_ID);
    final var request =
        new InflightActivateJobsRequest<ActivateJobsResponse>(
            getNextRequestId(),
            brokerRequest,
            spy(ServerStreamObserver.class),
            grpcRequest.getRequestTimeout()) {

          @Override
          public Either<Exception, Boolean> tryToSendActivatedJobs(
              final ActivateJobsResponse grpcResponse) {
            activatedJobRef.set(grpcResponse.getJobs(0));
            super.tryToSendActivatedJobs(grpcResponse);
            return Either.right(false);
          }
        };

    // when
    handler.internalActivateJobsRetry(request);
    waitUntil(request::isAborted);

    // then
    final var brokerRequests = brokerClient.getBrokerRequests();
    assertThat(brokerRequests)
        .describedAs("Expected 2 requests: 1 to activate jobs and 1 to fail a job")
        .hasSize(2);

    final var firstBrokerRequest = brokerRequests.get(0);
    assertThat(firstBrokerRequest).isInstanceOf(BrokerActivateJobsRequest.class);

    final var secondBrokerRequest = brokerRequests.get(1);
    assertThat(secondBrokerRequest).isInstanceOf(BrokerFailJobRequest.class);

    final var failRequest = (BrokerFailJobRequest) secondBrokerRequest;
    final var brokerRequestValue = failRequest.getRequestWriter();
    final var activatedJob = activatedJobRef.get();

    assertThat(failRequest.getKey()).isEqualTo(activatedJob.getKey());
    assertThat(brokerRequestValue.getRetries()).isEqualTo(activatedJob.getRetries());
    assertThat(brokerRequestValue.getRetryBackoff()).isEqualTo(0);
    assertThat(brokerRequestValue.getErrorMessageBuffer()).isNotNull();
    assertThat(failRequest.getPartitionGroup())
        .describedAs("fail request should inherit the activate request's partition group")
        .isEqualTo(DEFAULT_PHYSICAL_TENANT_ID);
  }

  @Test
  // issue https://github.com/camunda/camunda/issues/54159
  // before the fix, RoundRobinActivateJobsHandler returned early on
  // !isOpen(), skipping the delegate and leaving the request in activeRequests indefinitely.
  void shouldNotRetainActiveRequestWhenTimeoutFiresDuringBrokerActivation() {
    // given
    final long probeTimeout = 2000;
    final long requestTimeout = 5000;
    final var pendingBrokerResponse = new CompletableFuture<BrokerResponse<JobBatchRecord>>();
    final var customHandler =
        LongPollingActivateJobsHandler.<ActivateJobsResponse>newBuilder()
            .setBrokerClient(buildSinglePartitionBroker(pendingBrokerResponse))
            .setMaxMessageSize(MAX_MESSAGE_SIZE)
            .setLongPollingTimeout(requestTimeout)
            .setProbeTimeoutMillis(probeTimeout)
            .setMinEmptyResponses(FAILED_RESPONSE_THRESHOLD)
            .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
            .setResourceExhaustedExceptionProvider(Gateway.RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
            .setRequestCanceledExceptionProvider(Gateway.REQUEST_CANCELED_EXCEPTION_PROVIDER)
            .setMetricsFactory(LongPollingMetricsFactory.noop())
            .build();
    submitActorToActivateJobs(customHandler);

    final var request =
        toInflightActivateJobsRequest(
            ActivateJobsRequest.newBuilder()
                .setType(TYPE)
                .setMaxJobsToActivate(MAX_JOBS_TO_ACTIVATE)
                .setRequestTimeout(requestTimeout)
                .build());

    // request goes through broker (1st call: empty response) -> pending with long-poll timer
    customHandler.internalActivateJobsRetry(request);
    waitUntil(request::hasScheduledTimer);

    // probe fires: re-activates request against broker (2nd call: response pending)
    actorClock.addTime(Duration.ofMillis(probeTimeout + 1));
    Awaitility.await()
        .until(
            () ->
                customHandler.activeRequestsCountForJobType(DEFAULT_PHYSICAL_TENANT_ID, TYPE) > 0);

    // when
    // long-poll timeout fires: request closes while broker call is still in-flight
    actorClock.addTime(Duration.ofMillis(requestTimeout + 1));
    waitUntil(request::isTimedOut);

    // broker responds after request is already closed
    pendingBrokerResponse.complete(
        new BrokerResponse<>(
            new JobBatchRecord(),
            Protocol.START_PARTITION_ID,
            Protocol.encodePartitionId(Protocol.START_PARTITION_ID, 1L)));

    // then
    // request must be removed from activeRequests
    Awaitility.await()
        .until(
            () ->
                customHandler.activeRequestsCountForJobType(DEFAULT_PHYSICAL_TENANT_ID, TYPE) == 0);
  }

  @Test
  // issue https://github.com/camunda/camunda/issues/54159
  // before the fix, the jobTypeState entry was never removed after
  // all requests timed out, leaving stale failedAttempts that immediately blocked new requests.
  void shouldNotBlockNewRequestsAfterAllPendingRequestsTimedOut() {
    // given
    activateJobsAndWaitUntilBlocked(FAILED_RESPONSE_THRESHOLD);
    actorClock.addTime(Duration.ofMillis(LONG_POLLING_TIMEOUT));
    Awaitility.await()
        .until(() -> handler.pendingRequestsCountForJobType(DEFAULT_PHYSICAL_TENANT_ID, TYPE) == 0);

    activateJobsStub.addAvailableJobs(TYPE, 1);
    final var newRequest = getLongPollingActivateJobsRequest();
    handler.internalActivateJobsRetry(newRequest);

    // without stale state, the new request goes to broker and activates the available job
    Awaitility.await().until(newRequest::isCompleted);
    verify(newRequest.getResponseObserver(), times(1)).onCompleted();
  }

  private List<InflightActivateJobsRequest<ActivateJobsResponse>> activateJobsAndWaitUntilBlocked(
      final int amount) {
    return IntStream.range(0, amount)
        .boxed()
        .map(
            i -> {
              final InflightActivateJobsRequest<ActivateJobsResponse> request =
                  getLongPollingActivateJobsRequest();
              handler.internalActivateJobsRetry(request);
              waitUntil(request::hasScheduledTimer);
              return request;
            })
        .collect(Collectors.toList());
  }

  private InflightActivateJobsRequest<ActivateJobsResponse> getLongPollingActivateJobsRequest() {
    return getLongPollingActivateJobsRequest(TYPE);
  }

  private InflightActivateJobsRequest<ActivateJobsResponse> getLongPollingActivateJobsRequest(
      final String jobType) {
    return toInflightActivateJobsRequest(
        ActivateJobsRequest.newBuilder()
            .setType(jobType)
            .setMaxJobsToActivate(MAX_JOBS_TO_ACTIVATE)
            .build());
  }

  private InflightActivateJobsRequest<ActivateJobsResponse> toInflightActivateJobsRequest(
      final ActivateJobsRequest grpcRequest) {
    // requests must always carry a partition group before they are sent to the broker
    final var brokerRequest = RequestMapper.toActivateJobsRequest(grpcRequest);
    brokerRequest.setPartitionGroup(DEFAULT_PHYSICAL_TENANT_ID);
    return new InflightActivateJobsRequest<ActivateJobsResponse>(
        getNextRequestId(),
        brokerRequest,
        spy(ServerStreamObserver.class),
        grpcRequest.getRequestTimeout());
  }

  private long getNextRequestId() {
    return requestIdGenerator.getAndIncrement();
  }

  private void registerCustomHandlerWithNotification(
      final Consumer<BrokerActivateJobsRequest> notification) {
    brokerClient.registerHandler(
        BrokerActivateJobsRequest.class,
        (final BrokerActivateJobsRequest request) -> {
          notification.accept(request);
          return activateJobsStub.handle(request);
        });
  }

  /**
   * Throttle timers may fire a few hundred milliseconds after the clock moves, as idle actor
   * threads park between polls, so wait for the count to be reached and then check it doesn't grow.
   */
  private void awaitInvocationsSettledAt(final int invocations) throws Exception {
    verify(activateJobsStub, timeout(5000).atLeast(invocations)).handle(any());
    verify(activateJobsStub, after(300).times(invocations)).handle(any());
  }

  /**
   * A notification arriving while a request is in flight also repeats that request, so tests
   * counting wake-ups wait for in-flight requests to settle first.
   */
  private void awaitNoActiveRequests(
      final LongPollingActivateJobsHandler<ActivateJobsResponse> handler) {
    Awaitility.await()
        .until(() -> handler.activeRequestsCountForJobType(DEFAULT_PHYSICAL_TENANT_ID, TYPE) == 0);
  }

  /** Returns once the handler's actor has run everything submitted to it so far. */
  private void awaitHandlerActor() {
    handlerActor.call(() -> null).join();
  }

  private ActorControl submitActorToActivateJobs(
      final LongPollingActivateJobsHandler<ActivateJobsResponse> handler) {
    final var future = new CompletableFuture<ActorControl>();
    final var actor =
        Actor.newActor()
            .name("LongPollingHandler-Test")
            .actorStartedHandler(handler.andThen(future::complete))
            .build();
    actorScheduler.submitActor(actor);
    return future.join();
  }

  @SuppressWarnings("unchecked")
  private BrokerClient buildSinglePartitionBroker(
      final CompletableFuture<BrokerResponse<JobBatchRecord>> pendingProbeResponse) {
    final var clusterState = mock(BrokerClusterState.class);
    when(clusterState.isInitialized()).thenReturn(true);
    when(clusterState.getPartitionsCount()).thenReturn(1);
    when(clusterState.getPartitions()).thenReturn(List.of(Protocol.START_PARTITION_ID));
    when(clusterState.getLeaderForPartition(Protocol.START_PARTITION_ID))
        .thenReturn(BrokerMemberId.from(0));

    final var topologyManager = mock(BrokerTopologyManager.class);
    when(topologyManager.getTopology()).thenReturn(clusterState);
    when(topologyManager.getTopology(anyString())).thenReturn(clusterState);
    when(topologyManager.getClusterConfiguration())
        .thenReturn(CurrentClusterConfiguration.uninitialized());

    final var firstCallDone = new AtomicBoolean(false);
    final var broker = mock(BrokerClient.class);
    when(broker.getTopologyManager()).thenReturn(topologyManager);
    when(broker.sendRequest(any()))
        .thenAnswer(
            inv -> {
              if (firstCallDone.compareAndSet(false, true)) {
                return CompletableFuture.completedFuture(
                    new BrokerResponse<>(
                        new JobBatchRecord(),
                        Protocol.START_PARTITION_ID,
                        Protocol.encodePartitionId(Protocol.START_PARTITION_ID, 1L)));
              }
              return pendingProbeResponse;
            });
    return broker;
  }
}
