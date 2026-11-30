/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.logstreams.log.LogStreamBuilder;
import io.camunda.zeebe.scheduler.clock.ActorClock;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.stream.api.StreamClock;
import java.time.InstantSource;
import java.util.function.Supplier;

public final class LogStreamPartitionTransitionStep implements PartitionTransitionStep {

  private final Supplier<LogStreamBuilder> logStreamBuilderSupplier;

  public LogStreamPartitionTransitionStep() {
    this(LogStream::builder);
  }

  // Used for testing
  LogStreamPartitionTransitionStep(final Supplier<LogStreamBuilder> logStreamBuilderSupplier) {
    this.logStreamBuilderSupplier = logStreamBuilderSupplier;
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    try {
      final var logStream = context.getLogStream();
      if (logStream != null
          && (shouldInstallOnTransition(targetRole, context.getCurrentRole())
              || targetRole == Role.INACTIVE)) {
        context.setStreamClock(null);
        logStream.close();
        context.setLogStream(null);
      }
      return CompletableActorFuture.completed(null);
    } catch (final Exception e) {
      return CompletableActorFuture.completedExceptionally(e);
    }
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    try {
      if ((context.getLogStream() == null && targetRole != Role.INACTIVE)
          || shouldInstallOnTransition(targetRole, context.getCurrentRole())) {
        // the stream clock is read by every actor of the partition, so each reads its own thread's
        // clock: the time a timer of that actor is measured on
        final var clockSource =
            ActorClock.currentThreadOr(
                ActorClock.current() != null ? ActorClock.current() : InstantSource.system());
        context.setStreamClock(StreamClock.controllable(clockSource));
        context.setLogStream(buildLogStream(context));
      }
      return CompletableActorFuture.completed(null);
    } catch (final Exception e) {
      context.setStreamClock(null);
      context.setLogStream(null);
      return CompletableActorFuture.completedExceptionally(e);
    }
  }

  @Override
  public String getName() {
    return "LogStream";
  }

  private LogStream buildLogStream(final PartitionTransitionContext context) {
    final var flowControlCfg = context.getBrokerCfg().getFlowControl();
    final var requestLimitCfg =
        flowControlCfg.getRequest() != null
            ? flowControlCfg.getRequest()
            : context.getBrokerCfg().getBackpressure();
    final var ringBufferSizeMultiplier = 20;
    return logStreamBuilderSupplier
        .get()
        .withLogStorage(context.getLogStorage())
        .withLogName("logStream-" + context.getRaftPartition().name())
        .withPartitionId(context.getPartitionId())
        .withMaxFragmentSize(context.getMaxFragmentSize())
        .withClock(context.getStreamClock())
        .withRequestLimit(requestLimitCfg.buildLimit())
        .withWriteRateLimit(
            flowControlCfg.getWrite() != null ? flowControlCfg.getWrite().buildLimit() : null)
        .withInFlightCapacity(requestLimitCfg.maxConcurrency() * ringBufferSizeMultiplier)
        .withMeterRegistry(context.getPartitionTransitionMeterRegistry())
        .build();
  }

  private boolean shouldInstallOnTransition(final Role newRole, final Role currentRole) {
    return newRole == Role.LEADER
        || (newRole == Role.FOLLOWER && currentRole != Role.CANDIDATE)
        || (newRole == Role.CANDIDATE && currentRole != Role.FOLLOWER);
  }
}
