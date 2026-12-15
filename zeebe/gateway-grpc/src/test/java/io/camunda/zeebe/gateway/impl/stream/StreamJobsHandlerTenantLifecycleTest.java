/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivatedJob;
import io.camunda.zeebe.protocol.impl.stream.job.ActivatedJobImpl;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationProperties;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationPropertiesImpl;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.transport.stream.api.ClientStreamConsumer;
import io.camunda.zeebe.transport.stream.api.ClientStreamId;
import io.camunda.zeebe.transport.stream.api.ClientStreamer;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class StreamJobsHandlerTenantLifecycleTest {

  private static final String TENANT_A = "tenanta";

  private ActorScheduler sharedScheduler;
  private final List<ActorScheduler> createdSchedulers = new ArrayList<>();

  @BeforeEach
  void setUp() {
    sharedScheduler = newScheduler("shared", Thread.currentThread().getThreadGroup());
    sharedScheduler.start();
  }

  @AfterEach
  void tearDown() {
    for (final var scheduler : createdSchedulers) {
      try {
        scheduler.close();
      } catch (final Exception ignored) {
        // already stopped by test
      }
    }
  }

  @Test
  void shouldRemoveStreamsTerminateObserversAndSupportRecreationOnTenantSchedulerRelease()
      throws Exception {
    // given
    final var streamer = new RecordingClientStreamer();
    final var group1 = new ThreadGroup("gateway-tenanta-1");
    final var tenantScheduler1 = new RetirableSchedulingService(newScheduler("tenanta-1", group1));
    final var currentTenantScheduler =
        new AtomicReference<ActorSchedulingService>(tenantScheduler1);

    final var handler =
        new StreamJobsHandler(
            streamer,
            tenantId ->
                TENANT_A.equals(tenantId)
                    ? Optional.ofNullable(currentTenantScheduler.get())
                    : Optional.empty());
    sharedScheduler.submitActor(handler).join(10, TimeUnit.SECONDS);

    final var observer1 = new RecordingObserver();
    handler.handle("job-type", jobActivationProperties(), observer1, TENANT_A);

    await("first stream is registered")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(streamer.activeStreams).hasSize(1));
    final var streamId1 = streamer.activeStreams.keySet().iterator().next();

    // Push a job to verify delivery runs on the first tenant scheduler's thread group
    final var deliveryThread1 = new AtomicReference<Thread>();
    observer1.onNextCallback = () -> deliveryThread1.set(Thread.currentThread());
    streamer
        .activeStreams
        .get(streamId1)
        .push(BufferUtil.createCopy(new ActivatedJobImpl().setJobKey(1)))
        .join(10, TimeUnit.SECONDS);
    assertThat(deliveryThread1.get().getThreadGroup()).isSameAs(group1);

    // when - retire and stop tenant A's first scheduler (matching GatewayActorScheduler release)
    currentTenantScheduler.set(null);
    tenantScheduler1.retireAndStop();

    // then - active stream is removed from ClientStreamer and observer receives UNAVAILABLE
    await("stream is removed and observer terminated")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              assertThat(streamer.activeStreams).isEmpty();
              assertThat(observer1.errors).hasSize(1);
              assertThat(observer1.errors.getFirst())
                  .isInstanceOf(StatusRuntimeException.class)
                  .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                  .isEqualTo(Status.Code.UNAVAILABLE);
            });

    // and - late gRPC cancellation after scheduler stop does not fail or double-error
    observer1.triggerCancel();
    assertThat(observer1.errors).hasSize(1);

    // when - recreate tenant A's scheduler and register a new stream
    final var group2 = new ThreadGroup("gateway-tenanta-2");
    final var tenantScheduler2 = new RetirableSchedulingService(newScheduler("tenanta-2", group2));
    currentTenantScheduler.set(tenantScheduler2);

    final var observer2 = new RecordingObserver();
    handler.handle("job-type", jobActivationProperties(), observer2, TENANT_A);

    await("replacement stream is registered")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(streamer.activeStreams).hasSize(1));
    final var streamId2 = streamer.activeStreams.keySet().iterator().next();

    final var deliveryThread2 = new AtomicReference<Thread>();
    observer2.onNextCallback = () -> deliveryThread2.set(Thread.currentThread());
    streamer
        .activeStreams
        .get(streamId2)
        .push(BufferUtil.createCopy(new ActivatedJobImpl().setJobKey(2)))
        .join(10, TimeUnit.SECONDS);

    // then - new stream delivers on the recreated tenant scheduler and cancels cleanly
    assertThat(deliveryThread2.get().getThreadGroup()).isSameAs(group2);
    observer2.triggerCancel();
    await("replacement stream is removed on cancel")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(streamer.activeStreams).isEmpty());

    handler.closeAsync().join(10, TimeUnit.SECONDS);
  }

  @Test
  void shouldStillRemoveStreamOnCancelEvenIfTenantSchedulerStoppedAbruptly() throws Exception {
    // given - a tenant scheduler that stops without closing its actors first
    final var streamer = new RecordingClientStreamer();
    final var group = new ThreadGroup("gateway-tenanta-abrupt");
    final var tenantScheduler = newScheduler("tenanta-abrupt", group);
    tenantScheduler.start();

    final var handler =
        new StreamJobsHandler(
            streamer,
            tenantId ->
                TENANT_A.equals(tenantId) ? Optional.of(tenantScheduler) : Optional.empty());
    sharedScheduler.submitActor(handler).join(10, TimeUnit.SECONDS);

    final var observer = new RecordingObserver();
    handler.handle("job-type", jobActivationProperties(), observer, TENANT_A);

    await("stream is registered")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(streamer.activeStreams).hasSize(1));

    // when - stop the tenant scheduler abruptly, then cancel the gRPC stream
    tenantScheduler.stop().get(10, TimeUnit.SECONDS);
    observer.triggerCancel();

    // then - removal still executes on the live shared gateway actor
    await("stream is removed via live shared executor")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(streamer.activeStreams).isEmpty());

    handler.closeAsync().join(10, TimeUnit.SECONDS);
  }

  private JobActivationProperties jobActivationProperties() {
    return new JobActivationPropertiesImpl().setTimeout(10_000L);
  }

  private ActorScheduler newScheduler(final String name, final ThreadGroup group) {
    final var scheduler =
        ActorScheduler.newActorScheduler()
            .setSchedulerName(name)
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(0)
            .setActorThreadFactory(new DefaultActorThreadFactory(name + "-", group))
            .build();
    createdSchedulers.add(scheduler);
    return scheduler;
  }

  private static final class RetirableSchedulingService implements ActorSchedulingService {
    private final ActorScheduler delegate;
    private final Set<Actor> submitted = ConcurrentHashMap.newKeySet();

    private RetirableSchedulingService(final ActorScheduler delegate) {
      this.delegate = delegate;
      delegate.start();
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

  private static final class RecordingClientStreamer
      implements ClientStreamer<JobActivationProperties> {
    private final Map<ClientStreamId, ClientStreamConsumer> activeStreams =
        new ConcurrentHashMap<>();

    @Override
    public ActorFuture<ClientStreamId> add(
        final DirectBuffer streamType,
        final JobActivationProperties metadata,
        final ClientStreamConsumer clientStreamConsumer,
        final String partitionGroup) {
      final ClientStreamId id = new ClientStreamId() {};
      activeStreams.put(id, clientStreamConsumer);
      return CompletableActorFuture.completed(id);
    }

    @Override
    public ActorFuture<Void> remove(final ClientStreamId streamId) {
      activeStreams.remove(streamId);
      return CompletableActorFuture.completed(null);
    }

    @Override
    public void close() {}
  }

  private static final class RecordingObserver extends ServerCallStreamObserver<ActivatedJob> {
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private volatile Runnable onCancelHandler;
    private volatile Runnable onNextCallback;

    void triggerCancel() {
      final var handler = onCancelHandler;
      if (handler != null) {
        handler.run();
      }
    }

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public void setOnCancelHandler(final Runnable onCancelHandler) {
      this.onCancelHandler = onCancelHandler;
    }

    @Override
    public void setOnCloseHandler(final Runnable onCloseHandler) {}

    @Override
    public void setCompression(final String compression) {}

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setOnReadyHandler(final Runnable onReadyHandler) {}

    @Override
    public void request(final int count) {}

    @Override
    public void setMessageCompression(final boolean enable) {}

    @Override
    public void disableAutoInboundFlowControl() {}

    @Override
    public void onNext(final ActivatedJob value) {
      final var callback = onNextCallback;
      if (callback != null) {
        callback.run();
      }
    }

    @Override
    public void onError(final Throwable t) {
      errors.add(t);
    }

    @Override
    public void onCompleted() {}
  }
}
