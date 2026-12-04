/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.dto.BrokerRequest;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.gateway.api.job.ActivateJobsStub;
import io.camunda.zeebe.gateway.api.util.StubbedBrokerClient;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerActivateJobsRequest;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc.GatewayProtocol;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsFactory;
import io.camunda.zeebe.protocol.impl.record.value.job.JobBatchRecord;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.util.unit.DataSize;

final class LongPollingActivateJobsHandlerPurgeTest {

  private static final String TYPE = "testJob";
  private static final long LONG_POLLING_TIMEOUT = 5000;
  private static final long PROBE_TIMEOUT = 20000;
  // threshold of 3: after 3 failed attempts the next request goes pending immediately
  private static final int FAILED_RESPONSE_THRESHOLD = 3;
  private static final int MAX_JOBS_TO_ACTIVATE = 2;
  private static final long MAX_MESSAGE_SIZE = DataSize.ofMegabytes(4).toBytes();

  @RegisterExtension
  final ControlledActorSchedulerExtension actorScheduler = new ControlledActorSchedulerExtension();

  private final StubbedBrokerClient brokerClient = new StubbedBrokerClient();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private LongPollingActivateJobsHandler<Object> handler;
  private ActivateJobsStub activateJobsStub;

  @BeforeEach
  void setUp() {
    handler = buildHandler(brokerClient);

    activateJobsStub = new ActivateJobsStub();
    activateJobsStub.registerWith(brokerClient);
    // no jobs available — all activate attempts return empty responses
    activateJobsStub.addAvailableJobs(TYPE, 0);
  }

  @Test
  void shouldBeNoOpWhenActorNotStarted() {
    // handler.actor is null because we never submitted it to the scheduler
    assertThatCode(handler::onClusterIncarnationChanged).doesNotThrowAnyException();
  }

  @Test
  void shouldFailPendingRequestsOnPurge() {
    // given
    submitHandlerActor(handler);
    final var pending = buildRecordingRequest();
    makePending(pending.request);

    // when
    handler.onClusterIncarnationChanged();
    actorScheduler.workUntilDone();

    // then
    assertThat(pending.error.get()).isNotNull();
    assertThat(pending.error.get().getMessage()).containsIgnoringCase("purge");
  }

  @Test
  void shouldCompleteWithNoCancelledRequestsWhenActorNotStarted() {
    // when
    final var cancelledRequests = handler.cancelAllRequests();

    // then
    assertThat(cancelledRequests.join()).isZero();
  }

  @Test
  void shouldCancelPendingRequestsOnRequest() {
    // given
    submitHandlerActor(handler);
    final var pending = buildRecordingRequest();
    makePending(pending.request);

    // when
    final var cancelledRequests = handler.cancelAllRequests();
    actorScheduler.workUntilDone();

    // then
    assertThat(cancelledRequests.join()).isOne();
    assertThat(pending.error.get())
        .hasMessage(
            "Pending job activation requests have been cancelled through the management API. Please retry.");
  }

  @Test
  void shouldOnlyCancelRequestsWhichArrivedSinceTheLastCancel() {
    // given
    submitHandlerActor(handler);
    makePending(buildRecordingRequest().request);
    handler.cancelAllRequests();
    actorScheduler.workUntilDone();

    // when
    final var newRequest = buildRecordingRequest();
    makePending(newRequest.request);
    final var cancelledRequests = handler.cancelAllRequests();
    actorScheduler.workUntilDone();

    // then
    assertThat(cancelledRequests.join()).isOne();
    assertThat(newRequest.error.get()).isNotNull();
  }

  @Test
  void shouldCancelPendingRequestsOfAllPhysicalTenants() {
    // given
    submitHandlerActor(handler);
    final var defaultTenantRequest = buildRecordingRequest();
    final var otherTenantRequest = buildRecordingRequest("other-tenant");
    makePending(defaultTenantRequest.request);
    makePending(otherTenantRequest.request);

    // when
    final var cancelledRequests = handler.cancelAllRequests();
    actorScheduler.workUntilDone();

    // then
    assertThat(cancelledRequests.join()).isEqualTo(2);
    assertThat(defaultTenantRequest.error.get()).isNotNull();
    assertThat(otherTenantRequest.error.get()).isNotNull();
  }

  @Test
  void shouldNotResubmitActiveRequestCancelledWithoutJobs() throws Exception {
    // given - a request which is active on the broker while the cancel happens
    final var active = buildRecordingRequest();
    final var held = holdActivation(active.request, 1);
    handler = buildHandler(held.client);
    submitHandlerActor(handler);
    handler.internalActivateJobsRetry(active.request);
    actorScheduler.workUntilDone();
    handler.cancelAllRequests();
    actorScheduler.workUntilDone();

    // when - the broker answers afterwards
    held.release(active.request);

    // then - the cancelled request is not queued again
    assertThat(active.error.get()).isNotNull();
    assertThat(queuedRequestsGauge()).isZero();
  }

  @Test
  void shouldCompleteActiveRequestWhichAlreadySentJobs() throws Exception {
    // given - the first partition activates a job, the second one is still in flight
    activateJobsStub.addAvailableJobs(TYPE, 1);
    final var active = buildRecordingRequest();
    final var held = holdActivation(active.request, 2);
    handler = buildHandler(held.client);
    submitHandlerActor(handler);
    handler.internalActivateJobsRetry(active.request);
    actorScheduler.workUntilDone();

    // when
    final var cancelledRequests = handler.cancelAllRequests();
    actorScheduler.workUntilDone();
    held.release(active.request);

    // then - the client receives the job which was already activated for it
    assertThat(cancelledRequests.join()).isOne();
    assertThat(active.sentResponses).hasValue(1);
    assertThat(active.completed).hasValue(1);
    assertThat(active.error.get()).isNull();
  }

  @Test
  void shouldKeepTrackingNewRequestsWhenCancelledRequestFinishesLater() throws Exception {
    // given - an active request which sent jobs, cancelled while still in flight
    activateJobsStub.addAvailableJobs(TYPE, 1);
    final var active = buildRecordingRequest();
    final var held = holdActivation(active.request, 2);
    handler = buildHandler(held.client);
    submitHandlerActor(handler);
    handler.internalActivateJobsRetry(active.request);
    actorScheduler.workUntilDone();
    handler.cancelAllRequests();
    actorScheduler.workUntilDone();

    // and - a new request of the same type which waits for jobs
    final var newRequest = buildRecordingRequest();
    makePending(newRequest.request);

    // when - the cancelled request finishes afterwards
    held.release(active.request);

    // then - the new request can still be cancelled
    final var cancelledRequests = handler.cancelAllRequests();
    actorScheduler.workUntilDone();
    assertThat(cancelledRequests.join()).isOne();
    assertThat(newRequest.error.get()).isNotNull();
  }

  // -- helpers --

  /**
   * Exhausts the failure threshold so that the next retry enqueues the request as pending rather
   * than trying the broker again.
   */
  private void makePending(final InflightActivateJobsRequest<Object> request) {
    for (int i = 0; i <= FAILED_RESPONSE_THRESHOLD; i++) {
      handler.internalActivateJobsRetry(request);
      actorScheduler.workUntilDone();
    }
  }

  private double queuedRequestsGauge() {
    final var gauge =
        meterRegistry
            .find("zeebe.long.polling.queued.current")
            .tag("physicalTenant", DEFAULT_PHYSICAL_TENANT_ID)
            .tag("type", TYPE)
            .gauge();
    assertThat(gauge).isNotNull();
    return gauge.value();
  }

  private LongPollingActivateJobsHandler<Object> buildHandler(final BrokerClient client) {
    return LongPollingActivateJobsHandler.newBuilder()
        .setBrokerClient(client)
        .setMaxMessageSize(MAX_MESSAGE_SIZE)
        .setLongPollingTimeout(LONG_POLLING_TIMEOUT)
        .setProbeTimeoutMillis(PROBE_TIMEOUT)
        .setMinEmptyResponses(FAILED_RESPONSE_THRESHOLD)
        .setActivationResultMapper(
            response ->
                new JobActivationResult<>() {
                  @Override
                  public int getJobsCount() {
                    return response.brokerResponse().getJobKeys().size();
                  }

                  @Override
                  public List<ActivatedJob> getJobs() {
                    return Collections.emptyList();
                  }

                  @Override
                  public Object getActivateJobsResponse() {
                    return response;
                  }

                  @Override
                  public List<ActivatedJob> getJobsToDefer() {
                    return Collections.emptyList();
                  }
                })
        .setResourceExhaustedExceptionProvider(RuntimeException::new)
        .setRequestCanceledExceptionProvider(RuntimeException::new)
        .setMetricsFactory(new LongPollingMetricsFactory(meterRegistry, GatewayProtocol.REST))
        .build();
  }

  /**
   * Returns a broker client which holds back the broker response to the n-th activation of the
   * given request, so tests can act while that request is active, until {@link
   * HeldResponse#release} is called.
   */
  private HeldResponse holdActivation(
      final InflightActivateJobsRequest<Object> request, final int activationNumber) {
    final var client = spy(brokerClient);
    final var held = new HeldResponse();
    final var activations = new AtomicInteger();
    doAnswer(
            invocation -> {
              final BrokerRequest<?> brokerRequest = invocation.getArgument(0);
              if (brokerRequest == request.getRequest()
                  && activations.incrementAndGet() == activationNumber) {
                return held.response;
              }
              return invocation.callRealMethod();
            })
        .when(client)
        .sendRequest(any());
    held.client = client;
    return held;
  }

  private void submitHandlerActor(final LongPollingActivateJobsHandler<Object> handlerToSubmit) {
    final var ready = new CompletableFuture<Void>();
    final var actor =
        Actor.newActor()
            .name("TestHandler")
            .actorStartedHandler(handlerToSubmit.andThen(ignored -> ready.complete(null)))
            .build();
    actorScheduler.submitActor(actor);
    actorScheduler.workUntilDone();
    ready.join();
  }

  private RecordingRequest buildRecordingRequest() {
    return buildRecordingRequest(DEFAULT_PHYSICAL_TENANT_ID);
  }

  private RecordingRequest buildRecordingRequest(final String physicalTenantId) {
    final var recording = new RecordingRequest();
    // a real request, as the stubbed broker client dispatches by the exact request class
    final var brokerRequest =
        new BrokerActivateJobsRequest(TYPE)
            .setMaxJobsToActivate(MAX_JOBS_TO_ACTIVATE)
            .setTimeout(LONG_POLLING_TIMEOUT)
            .setTenantIds(Collections.emptyList())
            .setVariables(Collections.emptyList())
            .setWorker("test-worker");
    brokerRequest.setPartitionGroup(physicalTenantId);
    final ResponseObserver<Object> observer =
        new ResponseObserver<>() {
          @Override
          public void onCompleted() {
            recording.completed.incrementAndGet();
          }

          @Override
          public void onNext(final Object element) {
            recording.sentResponses.incrementAndGet();
          }

          @Override
          public boolean isCancelled() {
            return false;
          }

          @Override
          public void onError(final Throwable throwable) {
            recording.error.set(throwable);
          }
        };
    recording.request =
        new InflightActivateJobsRequest<>(2L, brokerRequest, observer, LONG_POLLING_TIMEOUT);
    return recording;
  }

  private final class HeldResponse {
    private final CompletableFuture<BrokerResponse<JobBatchRecord>> response =
        new CompletableFuture<>();
    private BrokerClient client;

    void release(final InflightActivateJobsRequest<Object> request) throws Exception {
      response.complete(activateJobsStub.handle(request.getRequest()));
      actorScheduler.workUntilDone();
    }
  }

  private static final class RecordingRequest {
    private final AtomicInteger sentResponses = new AtomicInteger();
    private final AtomicInteger completed = new AtomicInteger();
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    private InflightActivateJobsRequest<Object> request;
  }
}
