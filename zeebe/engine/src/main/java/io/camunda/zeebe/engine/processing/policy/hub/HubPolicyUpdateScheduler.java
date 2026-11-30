/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.zeebe.engine.processing.policy.PolicyUpdateOutcomeListener;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.AsyncTaskGroup;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Receives policy change sets from Hub on the leader of partition 1, and writes each one as the
 * {@code APPEND_CHUNK} commands of a policy update. The processors of the policy update apply and
 * commit it from there.
 *
 * <p>The scheduler owns the lifecycle and the threading; a {@link HubPolicyUpdateSender} decides
 * what each cycle does. The scheduler opens a {@link FanoutInbox} of the fan-out client for the
 * feed of the Hub target once partition 1 starts processing, and closes it when processing stops.
 * The inbox reads the feed on a thread of the client and keeps one delivery, so a cycle never waits
 * for Hub.
 *
 * <p>Every cycle runs one step of the sender on {@link AsyncTaskGroup#HUB_POLICY}, so neither the
 * stream processor nor other scheduled tasks wait for Hub, and schedules the next cycle after the
 * delay the step gives. A step that fails drops the current change set, and the next cycle follows
 * after {@link #RETRY_DELAY}; the inbox delivers it again. A new inbox starts after the last Hub
 * event that is finished and committed, with its report, which the client sends to Hub again if Hub
 * may not have it yet: first the one stored when the stream processor recovered, later the last one
 * the sender answered.
 *
 * <p>After a leader change, the scheduler first checks the Hub event the previous leader left in
 * progress. If its update still receives chunks, the sender cancels it, and the change set is
 * written again under a new update ID. If its update is being applied, the sender waits until it
 * finishes, and reports its outcome.
 */
@NullMarked
public final class HubPolicyUpdateScheduler implements StreamProcessorLifecycleAware {

  static final Duration RETRY_DELAY = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(HubPolicyUpdateScheduler.class);

  private final FanoutFactory fanoutFactory;
  private final String target;
  private final HubEventState hubEventState;
  private final PolicyUpdateState policyUpdateState;
  private final PolicyUpdateOutcomes outcomes = new PolicyUpdateOutcomes();

  /** Whether the scheduler may schedule its next cycle; set by the stream processor lifecycle. */
  private volatile boolean shouldReschedule;

  /** Guards against a second chain of cycles, as a scheduled task survives a pause. */
  private final AtomicBoolean taskScheduled = new AtomicBoolean();

  private @Nullable ReadonlyStreamProcessorContext processingContext;

  /** Created once processing of partition 1 starts; used only on the HUB_POLICY actor. */
  private @Nullable HubPolicyUpdateSender sender;

  /** Opened by a cycle and closed by the lifecycle; both hold the lock of the scheduler. */
  private @Nullable FanoutInbox inbox;

  public HubPolicyUpdateScheduler(
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final FanoutFactory fanoutFactory,
      final String target) {
    final var scheduledTaskState = scheduledTaskStateFactory.get();
    hubEventState = scheduledTaskState.getHubEventState();
    policyUpdateState = scheduledTaskState.getPolicyUpdateState();
    this.fanoutFactory = fanoutFactory;
    this.target = target;
  }

  /** The listener that the processors tell about committed outcomes. */
  public PolicyUpdateOutcomeListener outcomeListener() {
    return outcomes;
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    if (context.getPartitionId() != Protocol.DEPLOYMENT_PARTITION) {
      return;
    }
    processingContext = context;
    // recovery replayed only the committed log; a later read may see records not committed yet
    final var lastFinished = hubEventState.getLastFinished();
    final var answered =
        new ClientState(
            lastFinished.map(HubEvent::seqNo).orElse(0L),
            lastFinished.flatMap(HubReports::of).orElse(null));
    final var recoveredSender =
        new HubPolicyUpdateSender(
            policyUpdateState,
            outcomes,
            new PolicyChangeSetSplitter(PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET),
            context.getClock(),
            () -> UUID.randomUUID().toString(),
            answered);
    hubEventState
        .getLast()
        .filter(HubPolicyUpdateScheduler::isRunning)
        .map(this::cancelIfBuffering)
        .ifPresent(recoveredSender::takeOver);
    sender = recoveredSender;
    startProcessing();
  }

  private static boolean isRunning(final HubEvent event) {
    return event.status() == HubEventStatus.BUFFERING || event.status() == HubEventStatus.APPLYING;
  }

  /**
   * The command that cancels the running update, if it still receives chunks. An update whose
   * chunks are all buffered is being applied, even if no chunk is applied yet, so it runs to its
   * end.
   */
  private @Nullable PolicyUpdateRecord cancelIfBuffering(final HubEvent running) {
    if (running.status() != HubEventStatus.BUFFERING) {
      return null;
    }
    return policyUpdateState
        .getOpenUpdate()
        .filter(open -> open.getUpdate().getSeqNo() == running.seqNo() && !open.isApplying())
        .map(
            open ->
                new PolicyUpdateRecord()
                    .setPolicyId(open.getUpdate().getPolicyId())
                    .setPolicyVersion(open.getUpdate().getPolicyVersion())
                    .setBasePolicyVersion(open.getUpdate().getBasePolicyVersion())
                    .setSeqNo(open.getUpdate().getSeqNo())
                    .setUpdateId(open.getUpdate().getUpdateId())
                    .setChunkCount(open.getUpdate().getChunkCount())
                    .setErrorMessage(
                        "A new leader of partition 1 took over while the update was buffering"))
        .orElse(null);
  }

  @Override
  public void onResumed() {
    if (processingContext == null) {
      return;
    }
    startProcessing();
  }

  @Override
  public void onPaused() {
    stopProcessing();
  }

  @Override
  public void onClose() {
    stopProcessing();
  }

  @Override
  public void onFailed() {
    stopProcessing();
  }

  TaskResult runCycle(final TaskResultBuilder resultBuilder) {
    taskScheduled.set(false);
    Duration nextDelay = RETRY_DELAY;
    try {
      nextDelay = cycle(resultBuilder);
    } catch (final RuntimeException e) {
      LOG.warn("Failed to send a policy update from Hub; retrying in {}", RETRY_DELAY, e);
      Objects.requireNonNull(sender).reset();
    } finally {
      scheduleNext(nextDelay);
    }
    return resultBuilder.build();
  }

  private void startProcessing() {
    shouldReschedule = true;
    scheduleNext(Duration.ZERO);
  }

  private void stopProcessing() {
    final FanoutInbox stoppedInbox;
    synchronized (this) {
      shouldReschedule = false;
      stoppedInbox = inbox;
      inbox = null;
    }
    if (stoppedInbox != null) {
      stoppedInbox.close();
    }
  }

  private Duration cycle(final TaskResultBuilder resultBuilder) {
    final var openInbox = openInbox();
    if (openInbox == null) {
      return HubPolicyUpdateSender.WAIT_INTERVAL;
    }
    return Objects.requireNonNull(sender).step(resultBuilder, openInbox);
  }

  /**
   * Opens the inbox once, unless processing stopped; returns it. A change set that a previous inbox
   * delivered is dropped, as its delivery is canceled; the new inbox delivers it again.
   */
  private synchronized @Nullable FanoutInbox openInbox() {
    if (!shouldReschedule) {
      return null;
    }
    if (inbox == null) {
      final var currentSender = Objects.requireNonNull(sender);
      final var opened = fanoutFactory.inbox(target);
      try {
        opened.start(currentSender.answered());
      } catch (final RuntimeException e) {
        opened.close();
        throw e;
      }
      inbox = opened;
      currentSender.reset();
    }
    return inbox;
  }

  private void scheduleNext(final Duration delay) {
    if (!shouldReschedule || !taskScheduled.compareAndSet(false, true)) {
      return;
    }
    Objects.requireNonNull(processingContext)
        .getScheduleService()
        .runDelayedAsync(delay, this::runCycle, AsyncTaskGroup.HUB_POLICY);
  }
}
