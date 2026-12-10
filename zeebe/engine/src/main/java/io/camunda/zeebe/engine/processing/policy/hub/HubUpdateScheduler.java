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
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.protocol.Protocol;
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
 * Reads the Hub feed of a hub-managed physical tenant on the leader of partition 1, and answers
 * each event: a policy change set is written as a policy update, and reported once the engine
 * finished it; a management status is acknowledged.
 *
 * <p>The scheduler owns the lifecycle and the threading; a {@link HubPolicyUpdateSender} decides
 * what each cycle does. The scheduler runs in cycles on the {@link AsyncTaskGroup#HUB} actor while
 * partition 1 processes, so neither the stream processor nor other scheduled tasks wait for Hub.
 * The first cycle opens the inbox of the fan-out client, which reads the feed on a thread of the
 * library and keeps one delivery until it is answered. When processing pauses or stops, the inbox
 * is closed. A new inbox starts after the last change set that the engine finished, with its
 * report, which the client sends to Hub again if Hub may not have it yet; on the same leader, it
 * starts after the last answered event if that is later.
 */
@NullMarked
public final class HubUpdateScheduler implements StreamProcessorLifecycleAware {

  /** How long until the next cycle, after a cycle failed. */
  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(HubUpdateScheduler.class);

  private final FanoutFactory fanoutFactory;
  private final String target;
  private final Supplier<ScheduledTaskState> scheduledTaskStateFactory;

  /** Whether the scheduler may schedule its next cycle; set by the stream processor lifecycle. */
  private volatile boolean shouldReschedule;

  /** Guards against a second chain of cycles, as a scheduled task survives a pause. */
  private final AtomicBoolean taskScheduled = new AtomicBoolean();

  private @Nullable ReadonlyStreamProcessorContext processingContext;

  /** Read once partition 1 recovered; used only on the HUB actor. */
  private @Nullable HubEventState hubEventState;

  /** Created once partition 1 recovered; used only on the HUB actor. */
  private @Nullable HubPolicyUpdateSender sender;

  /**
   * Opened by a cycle and taken by the lifecycle, both under the lock of the scheduler. The
   * lifecycle closes it after it releases the lock.
   */
  private @Nullable FanoutInbox inbox;

  public HubUpdateScheduler(
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final FanoutFactory fanoutFactory,
      final String target) {
    this.scheduledTaskStateFactory = scheduledTaskStateFactory;
    this.fanoutFactory = fanoutFactory;
    this.target = target;
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    if (context.getPartitionId() != Protocol.DEPLOYMENT_PARTITION) {
      return;
    }
    processingContext = context;
    final var scheduledTaskState = scheduledTaskStateFactory.get();
    hubEventState = scheduledTaskState.getHubEventState();
    sender =
        new HubPolicyUpdateSender(
            hubEventState,
            scheduledTaskState.getPolicyUpdateState(),
            new PolicyChangeSetSplitter(PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET),
            context.getClock(),
            () -> UUID.randomUUID().toString());
    startProcessing();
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

  private TaskResult runCycle(final TaskResultBuilder resultBuilder) {
    taskScheduled.set(false);
    Duration nextDelay = RETRY_DELAY;
    try {
      nextDelay = cycle(resultBuilder);
    } catch (final RuntimeException e) {
      Objects.requireNonNull(sender).reset();
      if (shouldReschedule) {
        LOG.warn("Failed to answer an event from Hub; retrying in {}", RETRY_DELAY, e);
      } else {
        LOG.debug("Failed to answer an event from Hub after processing stopped", e);
      }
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
      return HubPolicyUpdateSender.POLL_INTERVAL;
    }
    return Objects.requireNonNull(sender).step(resultBuilder, openInbox);
  }

  /**
   * Opens the inbox once, unless processing stopped; returns it. A change set that a previous inbox
   * delivered is dropped, as closing that inbox canceled its delivery; the new inbox delivers it
   * again.
   */
  private synchronized @Nullable FanoutInbox openInbox() {
    if (!shouldReschedule) {
      return null;
    }
    if (inbox == null) {
      final var currentSender = Objects.requireNonNull(sender);
      final var opened = fanoutFactory.inbox(target);
      try {
        opened.start(startState());
      } catch (final RuntimeException e) {
        opened.close();
        throw e;
      }
      inbox = opened;
      currentSender.reset();
    }
    return inbox;
  }

  /**
   * Where the feed continues: after the last event that this scheduler answered, or after the last
   * change set that the engine finished, whichever is later. A new leader only has the latter, so
   * it answers a management status after that change set again.
   */
  private ClientState startState() {
    final var lastFinished = Objects.requireNonNull(hubEventState).getLastFinished();
    final var stored =
        new ClientState(
            lastFinished.map(HubEvent::seqNo).orElse(0L),
            lastFinished.flatMap(HubReports::of).orElse(null));
    return Objects.requireNonNull(sender)
        .answered()
        .filter(answered -> answered.lastSequence() >= stored.lastSequence())
        .orElse(stored);
  }

  private void scheduleNext(final Duration delay) {
    if (!shouldReschedule || !taskScheduled.compareAndSet(false, true)) {
      return;
    }
    Objects.requireNonNull(processingContext)
        .getScheduleService()
        .runDelayedAsync(delay, this::runCycle, AsyncTaskGroup.HUB);
  }
}
