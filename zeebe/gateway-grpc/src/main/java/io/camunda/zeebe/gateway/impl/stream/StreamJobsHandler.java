/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.stream;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;

import io.camunda.zeebe.gateway.ResponseMapper;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivatedJob;
import io.camunda.zeebe.protocol.impl.stream.job.ActivatedJobImpl;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationProperties;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.TenantActorRegistry;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.transport.stream.api.ClientStreamBlockedException;
import io.camunda.zeebe.transport.stream.api.ClientStreamConsumer;
import io.camunda.zeebe.transport.stream.api.ClientStreamId;
import io.camunda.zeebe.transport.stream.api.ClientStreamer;
import io.camunda.zeebe.util.VisibleForTesting;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class StreamJobsHandler extends Actor {
  private static final Logger LOGGER = LoggerFactory.getLogger(StreamJobsHandler.class);

  private final ClientStreamer<JobActivationProperties> jobStreamer;
  private final @Nullable TenantActorRegistry<StreamJobsHandler> tenantHandlers;
  private final @Nullable ActorControl cleanupExecutor;
  private final Set<ActiveStream> activeStreams = new HashSet<>();
  private boolean closing;

  public StreamJobsHandler(final ClientStreamer<JobActivationProperties> jobStreamer) {
    this(jobStreamer, ignored -> Optional.empty());
  }

  public StreamJobsHandler(
      final ClientStreamer<JobActivationProperties> jobStreamer,
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider) {
    this.jobStreamer = jobStreamer;
    cleanupExecutor = null;
    tenantHandlers =
        TenantActorRegistry.forActors(
            tenantSchedulingServiceProvider,
            physicalTenantId -> new StreamJobsHandler(jobStreamer, physicalTenantId, actor));
  }

  private StreamJobsHandler(
      final ClientStreamer<JobActivationProperties> jobStreamer,
      final String physicalTenantId,
      final ActorControl cleanupExecutor) {
    super(
        "StreamJobsHandler-" + physicalTenantId,
        null,
        Map.of(ACTOR_PROP_PHYSICAL_TENANT, physicalTenantId));
    this.jobStreamer = jobStreamer;
    this.cleanupExecutor = cleanupExecutor;
    tenantHandlers = null;
  }

  @Override
  protected void onActorClosing() {
    if (tenantHandlers != null) {
      tenantHandlers.close();
    }
    final List<ActiveStream> streams;
    synchronized (activeStreams) {
      closing = true;
      streams = List.copyOf(activeStreams);
      activeStreams.clear();
    }
    if (!streams.isEmpty()) {
      final var error = retiredError();
      for (final var stream : streams) {
        stream.closeWithError(error);
      }
    }
  }

  public void handle(
      final String jobType,
      final JobActivationProperties jobActivationProperties,
      final ServerCallStreamObserver<ActivatedJob> responseObserver,
      final String physicalTenantId) {
    // TODO(#14452): move validations to RequestMapper and convert
    //  to exceptions that can be used in the GrpcErrorMapper
    if (jobType.isBlank()) {
      handleError(responseObserver, "type", "present", "blank");
      return;
    }
    if (jobActivationProperties.timeout() < 1) {
      handleError(
          responseObserver,
          "timeout",
          "greater than zero",
          Long.toString(jobActivationProperties.timeout()));
      return;
    }
    final var delegate =
        tenantHandlers != null ? tenantHandlers.getOrCreate(physicalTenantId) : null;
    if (delegate != null) {
      delegate.handleInternal(jobType, jobActivationProperties, responseObserver, physicalTenantId);
      return;
    }
    handleInternal(jobType, jobActivationProperties, responseObserver, physicalTenantId);
  }

  private void handleInternal(
      final String jobType,
      final JobActivationProperties jobActivationProperties,
      final ServerCallStreamObserver<ActivatedJob> responseObserver,
      final String physicalTenantId) {
    final var streamType = wrapString(jobType);
    // Run stream removal and registration completion on the live shared gateway actor so cleanup
    // still executes even if a per-tenant scheduler is retired.
    final var removerExecutor = cleanupExecutor != null ? cleanupExecutor : actor;
    final var cleaner = new AsyncJobStreamRemover(jobStreamer, removerExecutor);
    final var stream = new ActiveStream(responseObserver, cleaner);
    final var consumer =
        new JobStreamConsumer(responseObserver, actor, physicalTenantId, stream::closeWithError);

    final Runnable onCancelOrClose =
        () -> {
          removeActiveStream(stream);
          stream.cancel();
        };

    // setting the handlers has to be done before the call is started, so we cannot do it in the
    // actor callbacks, which is why the remover can handle being called out of order
    responseObserver.setOnCloseHandler(onCancelOrClose);
    responseObserver.setOnCancelHandler(onCancelOrClose);

    if (!admitStream(stream)) {
      stream.closeWithError(retiredError());
      return;
    }

    try {
      actor.run(
          () ->
              jobStreamer
                  .add(streamType, jobActivationProperties, consumer, physicalTenantId)
                  .onComplete(
                      (streamId, error) -> onStreamAdded(stream, streamId, error),
                      removerExecutor));
    } catch (final RuntimeException e) {
      removeActiveStream(stream);
      onStreamAdded(stream, null, e);
    }
  }

  private boolean admitStream(final ActiveStream stream) {
    synchronized (activeStreams) {
      if (closing || isActorClosed()) {
        return false;
      }
      activeStreams.add(stream);
      return true;
    }
  }

  private void removeActiveStream(final ActiveStream stream) {
    synchronized (activeStreams) {
      activeStreams.remove(stream);
    }
  }

  private static StatusRuntimeException retiredError() {
    return Status.UNAVAILABLE
        .withDescription("Job stream handler retired; reconnect to resume streaming")
        .asRuntimeException();
  }

  private void onStreamAdded(
      final ActiveStream stream,
      final @Nullable ClientStreamId streamId,
      final @Nullable Throwable error) {
    // the only possible reason it would fail is due to the actor being closed, meaning we would be
    // shutting down or a fatal error occurred; in either case, retrying would do no good
    if (error != null) {
      LOGGER.warn("Failed to register new job stream", error);
      removeActiveStream(stream);
      stream.closeWithError(
          Status.UNAVAILABLE
              .withDescription("Failed to register new job stream")
              .withCause(error)
              .augmentDescription("Cause: " + error.getMessage())
              .asRuntimeException());
      return;
    }

    stream.cleaner.streamId(streamId);
  }

  private void handleError(
      final ServerCallStreamObserver<ActivatedJob> responseObserver,
      final String field,
      final String expectation,
      final String actual) {
    final var format = "Expected to stream activated jobs with %s to be %s, but it was %s";
    final String errorMessage = format.formatted(field, expectation, actual);
    responseObserver.onError(
        new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription(errorMessage)));
  }

  private static final class ActiveStream {
    private final ServerCallStreamObserver<ActivatedJob> responseObserver;
    private final AsyncJobStreamRemover cleaner;
    private final AtomicBoolean terminated = new AtomicBoolean(false);

    private ActiveStream(
        final ServerCallStreamObserver<ActivatedJob> responseObserver,
        final AsyncJobStreamRemover cleaner) {
      this.responseObserver = responseObserver;
      this.cleaner = cleaner;
    }

    private void cancel() {
      terminated.set(true);
      cleaner.run();
    }

    private void closeWithError(final Throwable error) {
      if (terminated.compareAndSet(false, true)) {
        cleaner.run();
        try {
          responseObserver.onError(error);
        } catch (final Exception e) {
          LOGGER.debug("Failed to signal job stream error to observer", e);
        }
      }
    }
  }

  @VisibleForTesting("Allow unit testing behavior")
  static final class JobStreamConsumer implements ClientStreamConsumer {
    private final ServerCallStreamObserver<ActivatedJob> responseObserver;
    private final ConcurrencyControl executor;
    private final String physicalTenantId;
    private final Consumer<Throwable> errorHandler;

    @VisibleForTesting("Allow unit testing behavior")
    JobStreamConsumer(
        final ServerCallStreamObserver<ActivatedJob> responseObserver,
        final ConcurrencyControl executor,
        final String physicalTenantId) {
      this(responseObserver, executor, physicalTenantId, responseObserver::onError);
    }

    private JobStreamConsumer(
        final ServerCallStreamObserver<ActivatedJob> responseObserver,
        final ConcurrencyControl executor,
        final String physicalTenantId,
        final Consumer<Throwable> errorHandler) {
      this.responseObserver = responseObserver;
      this.executor = executor;
      this.physicalTenantId = physicalTenantId;
      this.errorHandler = errorHandler;
    }

    @Override
    public ActorFuture<Void> push(final DirectBuffer payload) {
      final var result = new CompletableActorFuture<Void>();
      try {
        executor
            .call(
                () -> {
                  handlePushedJob(payload, result);
                  return null;
                })
            .onComplete(
                (ignored, error) -> {
                  if (error != null) {
                    errorHandler.accept(error);
                    if (!result.isDone()) {
                      result.completeExceptionally(error);
                    }
                  }
                },
                Runnable::run);
      } catch (final Exception e) {
        // only possible failure here is that the actor is not running, so close the stream
        // preemptively
        errorHandler.accept(e);
        if (!result.isDone()) {
          result.completeExceptionally(e);
        }
      }

      return result;
    }

    private void handlePushedJob(
        final DirectBuffer payload, final CompletableActorFuture<Void> result) {
      final var deserializedJob = new ActivatedJobImpl();
      final ActivatedJob activatedJob;

      if (!responseObserver.isReady()) {
        result.completeExceptionally(
            new ClientStreamBlockedException(
                "Expected to push payload (size = '%d') to stream, but stream is blocked"
                    .formatted(payload.capacity())));
        return;
      }

      // fail push on serialization errors, but no need to close the client stream
      try {
        deserializedJob.wrap(payload);
        activatedJob = ResponseMapper.toActivatedJob(deserializedJob, physicalTenantId);
      } catch (final Exception e) {
        result.completeExceptionally(e);
        return;
      }

      try {
        responseObserver.onNext(activatedJob);
        result.complete(null);
      } catch (final Exception e) {
        errorHandler.accept(e);
        result.completeExceptionally(e);
      }
    }
  }

  @VisibleForTesting("Allow unit testing behavior")
  static final class AsyncJobStreamRemover implements Runnable {
    private final ClientStreamer<JobActivationProperties> jobStreamer;
    private final Executor executor;

    private boolean isRemoved;
    private ClientStreamId streamId;

    @VisibleForTesting("Allow unit testing behavior")
    AsyncJobStreamRemover(
        final ClientStreamer<JobActivationProperties> jobStreamer, final Executor executor) {
      this.jobStreamer = jobStreamer;
      this.executor = executor;
    }

    @Override
    public void run() {
      executor.execute(this::remove);
    }

    @VisibleForTesting("Allow unit testing behavior")
    void streamId(final ClientStreamId streamId) {
      executor.execute(() -> setStreamId(streamId));
    }

    private void remove() {
      isRemoved = true;

      if (streamId != null) {
        jobStreamer.remove(streamId);
      }
    }

    private void setStreamId(final ClientStreamId streamId) {
      if (isRemoved) {
        jobStreamer.remove(streamId);
        return;
      }

      this.streamId = streamId;
    }
  }
}
