/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.engine.impl.BoundedScheduledCommandCache;
import io.camunda.zeebe.broker.engine.impl.ScheduledCommandCacheMetrics.BoundedCommandCacheMetrics;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.MessageBatchIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.RecordProcessor;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.impl.SkipPositionsFilter;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.stream.impl.StreamProcessorBuilder;
import io.camunda.zeebe.stream.impl.StreamProcessorMode;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import org.slf4j.Logger;

public final class StreamProcessorTransitionStep implements PartitionTransitionStep {

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;

  private final StreamProcessorCreator streamProcessorCreator;

  public StreamProcessorTransitionStep() {
    this(StreamProcessorTransitionStep::createStreamProcessor);
  }

  // Used for testing
  public StreamProcessorTransitionStep(
      final BiFunction<PartitionTransitionContext, Role, StreamProcessor> streamProcessorCreator) {
    this((context, term, role) -> streamProcessorCreator.apply(context, role));
  }

  private StreamProcessorTransitionStep(final StreamProcessorCreator streamProcessorCreator) {
    this.streamProcessorCreator = streamProcessorCreator;
  }

  @Override
  public void onNewRaftRole(final PartitionTransitionContext context, final Role newRole) {
    final var currentRole = context.getCurrentRole();
    final var streamprocessor = context.getStreamProcessor();
    if (streamprocessor == null) {
      return;
    }
    if (shouldInstallOnTransition(newRole, currentRole) || newRole == Role.INACTIVE) {
      // Right now this step has no value. But in future, we hope to remove `prepareTransition`
      // step. Then we will be closing the steps asynchronously. At that time we need to stop/pause
      // the services until the transition is complete.
      streamprocessor.pauseProcessing();
    }
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var concurrencyControl = context.getConcurrencyControl();
    final var currentRole = context.getCurrentRole();
    final var streamprocessor = context.getStreamProcessor();

    if (streamprocessor != null
        && (shouldInstallOnTransition(targetRole, currentRole) || targetRole == Role.INACTIVE)) {
      context.getComponentHealthMonitor().removeComponent(streamprocessor);
      final ActorFuture<Void> future = streamprocessor.closeAsync();
      future.onComplete(
          (success, error) -> {
            if (error == null) {
              context.setStreamProcessor(null);
            }
          });
      return future;
    } else {
      return concurrencyControl.createCompletedFuture();
    }
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var currentRole = context.getCurrentRole();
    final var concurrencyControl = context.getConcurrencyControl();

    if (shouldInstallOnTransition(targetRole, currentRole)
        || (context.getStreamProcessor() == null && targetRole != Role.INACTIVE)) {
      final StreamProcessor streamProcessor =
          streamProcessorCreator.create(context, term, targetRole);
      context.setStreamProcessor(streamProcessor);
      final ActorFuture<Void> openFuture = streamProcessor.openAsync(!context.shouldProcess());
      final ActorFuture<Void> future = concurrencyControl.createFuture();

      openFuture.onComplete(
          (nothing, err) -> {
            if (err == null) {
              // Have to pause/resume it here in case the state changed after streamProcessor was
              // created
              if (!context.shouldProcess()) {
                streamProcessor.pauseProcessing();
              } else {
                streamProcessor.resumeProcessing();
              }

              context.getComponentHealthMonitor().registerComponent(streamProcessor);
              future.complete(null);
            } else {
              future.completeExceptionally(err);
            }
          });

      return future;
    }

    return concurrencyControl.createCompletedFuture();
  }

  @Override
  public String getName() {
    return "StreamProcessor";
  }

  private boolean shouldInstallOnTransition(final Role newRole, final Role currentRole) {
    return newRole == Role.LEADER
        || (newRole == Role.FOLLOWER && currentRole != Role.CANDIDATE)
        || (newRole == Role.CANDIDATE && currentRole != Role.FOLLOWER);
  }

  // EngineCfg can't set these: the max message size is a network setting and the version check
  // flag an experimental broker setting
  static EngineConfiguration createEngineConfiguration(final BrokerCfg brokerCfg) {
    return brokerCfg
        .getExperimental()
        .getEngine()
        .createEngineConfiguration()
        .setMaxResponseMessageSize((int) brokerCfg.getNetwork().getMaxMessageSizeInBytes())
        .setVersionCheckRestrictionEnabled(
            brokerCfg.getExperimental().isVersionCheckRestrictionEnabled());
  }

  /**
   * Starts the stream processor's builder with the hooks that keep this broker from leading a
   * partition it cannot run: a record from a newer broker version, or state that this broker cannot
   * run. The broker then hands leadership over to a replica that runs the given minimum version or
   * newer.
   */
  static StreamProcessorBuilder newProcessorBuilder(
      final PartitionTransitionContext context, final long term) {
    return StreamProcessor.builder()
        .onRecordFromNewerVersion(
            recordVersion ->
                context
                    .getConcurrencyControl()
                    .run(() -> stopLeading(context, term, Optional.of(recordVersion))))
        .onIncompatibleState(
            failure ->
                context
                    .getConcurrencyControl()
                    .run(() -> stopLeading(context, term, failure.minimumVersion())));
  }

  /**
   * Keeps this broker from leading the partition: it will not campaign again until it is restarted,
   * and it hands leadership over or steps down if it still leads the term the stream processor was
   * created for. The Raft partition is consulted instead of the transition context because the
   * context only learns the new term and role once the transition completes, which a failing stream
   * processor can precede.
   *
   * <p>Without the flag, priority election can elect this broker again right after it stepped down.
   *
   * @param minimumVersion the lowest broker version a replica must run to take over leadership;
   *     empty if no version is known to be safe, so leadership is not handed over
   */
  private static void stopLeading(
      final PartitionTransitionContext context,
      final long term,
      final Optional<VersionInfo> minimumVersion) {
    LOG.info(
        "Partition {} cannot be led by this broker until it is upgraded. This broker will not "
            + "campaign for it anymore.",
        context.getPartitionId());
    final var raftPartition = context.getRaftPartition();
    // Raft runs both on its own thread in submission order, so the flag is set before stepping down
    raftPartition.disallowCampaigning();
    if (raftPartition.getRole() != Role.LEADER || raftPartition.term() != term) {
      return;
    }

    final var target =
        minimumVersion.flatMap(
            version ->
                HandOffTargetSelector.select(
                    raftPartition.members(),
                    context.getMembershipService(),
                    raftPartition.id().group(),
                    version));
    if (target.isPresent()) {
      LOG.info(
          "Handing leadership of partition {} in term {} over to {}",
          context.getPartitionId(),
          term,
          target.get());
      raftPartition.handOffLeadershipTo(target.get());
    } else {
      LOG.info(
          "Stepping down from leadership of partition {} in term {}, {}",
          context.getPartitionId(),
          term,
          minimumVersion
              .map(version -> "no replica runs version " + version + " or newer")
              .orElse("no broker version is known to run its state"));
      raftPartition.stepDown();
    }
  }

  private static StreamProcessor createStreamProcessor(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final StreamProcessorMode streamProcessorMode =
        targetRole == Role.LEADER ? StreamProcessorMode.PROCESSING : StreamProcessorMode.REPLAY;

    final var engineCfg = createEngineConfiguration(context.getBrokerCfg());

    final var engine =
        context
            .getEngineFactory()
            .createEngine(context.getEngineDependencies(), engineCfg, context.getSecurityConfig());
    final List<RecordProcessor> recordProcessors =
        List.of(engine, context.getCheckpointProcessor());

    // Set the scaling progress supplier to prevent checkpointing during scaling
    context.getCheckpointProcessor().setScalingInProgressSupplier(engine::isScalingInProgress);

    // Set the partition count supplier to use dynamic partition counts from routing information
    context
        .getCheckpointProcessor()
        .setPartitionCountSupplier(
            () ->
                engine.getCurrentPartitionCount(
                    context.getBrokerCfg().getCluster().getPartitionsCount()));

    final var scheduledCommandCache =
        BoundedScheduledCommandCache.ofIntent(
            new BoundedCommandCacheMetrics(context.getPartitionTransitionMeterRegistry()),
            TimerIntent.TRIGGER,
            JobIntent.TIME_OUT,
            JobIntent.RECUR_AFTER_BACKOFF,
            MessageBatchIntent.EXPIRE);
    final var processingFilter =
        SkipPositionsFilter.of(context.getBrokerCfg().getProcessing().skipPositions());

    return newProcessorBuilder(context, term)
        .meterRegistry(context.getPartitionTransitionMeterRegistry())
        .openTelemetry(context.getOpenTelemetry())
        .logStream(context.getLogStream())
        .partitionId(context.partitionId())
        .actorSchedulingService(context.getActorSchedulingService())
        .zeebeDb(context.getZeebeDb())
        .recordProcessors(recordProcessors)
        .commandResponseWriter(context.getCommandApiService().newCommandResponseWriter())
        .maxCommandsInBatch(context.getBrokerCfg().getProcessing().getMaxCommandsInBatch())
        .maxRecoverableRetries(context.getBrokerCfg().getProcessing().getMaxRecoverableRetries())
        .maxPendingSideEffects(context.getBrokerCfg().getProcessing().getMaxPendingSideEffects())
        .setScheduledTaskCheckInterval(
            context.getBrokerCfg().getProcessing().getScheduledTaskCheckInterval())
        .processingFilter(processingFilter)
        .listener(
            processedPosition ->
                context.getLogStream().getFlowControl().onProcessed(processedPosition))
        .addLifecycleListener(
            new StreamProcessorLifecycleAware() {
              @Override
              public void onRecovered(final ReadonlyStreamProcessorContext ignored) {
                context.getCommandApiService().onRecovered(context.getPartitionId());
              }

              @Override
              public void onPaused() {
                context.getCommandApiService().onPaused(context.getPartitionId());
              }

              @Override
              public void onResumed() {
                context.getCommandApiService().onResumed(context.getPartitionId());
              }
            })
        .streamProcessorMode(streamProcessorMode)
        .partitionCommandSender(context.getPartitionCommandSender())
        .scheduledCommandCache(scheduledCommandCache)
        .clock(context.getStreamClock())
        .build();
  }

  @FunctionalInterface
  private interface StreamProcessorCreator {
    StreamProcessor create(PartitionTransitionContext context, long term, Role targetRole);
  }
}
