/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.PolicyChangeSetEvent;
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
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the Hub feed of a hub-managed physical tenant on the leader of partition 1, and answers
 * each event: an event that the engine handles goes to the {@link HubEventHandler} of its type, and
 * is reported once the engine ended it; a management status is acknowledged.
 *
 * <p>The {@link HubWorkflowState} of the scheduler, with the methods that change it:
 *
 * <pre>{@code
 * STOPPED -------- start() -------> SCHEDULED ----- startProcessingLoop() -----> PROCESSING
 *  ^    ^                            |     ^ ^                                    |       |
 *  |    |                     stop() |     | +------- stopProcessingLoop() -------+       |
 *  |    |                            v     | start()                                      |
 *  |    +---------------------- INTERRUPTED                                               |
 *  |      startProcessingLoop(): the cycle is skipped                                     |
 *  |                                                                                      |
 *  +--------------------------------------- stop() ---------------------------------------+
 *
 * start():  onRecovered, onResumed
 * stop():   onPaused, onClose, onFailed
 * startProcessingLoop(), stopProcessingLoop(): when a cycle begins and ends
 * }</pre>
 *
 * <p>The scheduler owns the lifecycle and the threading; a {@link HubFeedReader} decides what each
 * cycle does. The scheduler runs in cycles on the {@link AsyncTaskGroup#HUB} actor while partition
 * 1 processes, so neither the stream processor nor other scheduled tasks wait for Hub. The first
 * cycle opens the inbox of the fan-out client, which reads the feed on a thread of the library and
 * keeps one delivery until it is answered. When processing pauses or stops, the inbox is closed. A
 * new inbox starts after the last Hub event that the engine finished, with its report, which the
 * client sends to Hub again if Hub may not have it yet; on the same leader, it starts after the
 * last answered event if that is later.
 */
@NullMarked
final class HubUpdateScheduler implements StreamProcessorLifecycleAware {

  /** How long until the next cycle, after a cycle failed. */
  static final Duration RETRY_DELAY = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(HubUpdateScheduler.class);

  private final FanoutFactory fanoutFactory;
  private final String target;
  private final Supplier<ScheduledTaskState> scheduledTaskStateFactory;
  private final Function<ScheduledTaskState, HubEventHandler<PolicyChangeSetEvent>>
      policyChangeSetHandlerFactory;

  private final HubWorkflowState workflowState = new HubWorkflowState();

  private @Nullable ReadonlyStreamProcessorContext processingContext;

  /** Read once partition 1 recovered; used only on the HUB actor. */
  private @Nullable HubEventState hubEventState;

  /** Created once partition 1 recovered; used only on the HUB actor. */
  private @Nullable HubFeedReader reader;

  /**
   * Opened by a cycle and taken by the lifecycle, both under the lock of the scheduler. The
   * lifecycle closes it after it releases the lock.
   */
  private @Nullable FanoutInbox inbox;

  /**
   * @param scheduledTaskStateFactory the state that the cycles read
   * @param policyChangeSetHandlerFactory creates the handler of the policy change sets from that
   *     state; called only on partition 1
   * @param fanoutFactory opens the inbox of the feed
   * @param target the target whose feed is read
   */
  HubUpdateScheduler(
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final Function<ScheduledTaskState, HubEventHandler<PolicyChangeSetEvent>>
          policyChangeSetHandlerFactory,
      final FanoutFactory fanoutFactory,
      final String target) {
    this.scheduledTaskStateFactory = scheduledTaskStateFactory;
    this.policyChangeSetHandlerFactory = policyChangeSetHandlerFactory;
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
    reader = new HubFeedReader(policyChangeSetHandlerFactory.apply(scheduledTaskState));
    start();
  }

  @Override
  public void onResumed() {
    if (processingContext == null) {
      return;
    }
    start();
  }

  @Override
  public void onPaused() {
    stop();
  }

  @Override
  public void onClose() {
    stop();
  }

  @Override
  public void onFailed() {
    stop();
  }

  private TaskResult runCycle(final TaskResultBuilder resultBuilder) {
    if (!workflowState.startProcessingLoop()) {
      return resultBuilder.build();
    }

    Duration nextDelay = RETRY_DELAY;
    try {
      nextDelay = cycle(resultBuilder);
    } catch (final RuntimeException e) {
      Objects.requireNonNull(reader).reset();
      if (workflowState.isInProcessingLoop()) {
        LOG.warn("Hub cycle failed; retrying in {}", RETRY_DELAY, e);
      } else {
        LOG.debug("Hub cycle failed after processing stopped", e);
      }
    } finally {
      if (workflowState.stopProcessingLoop()) {
        schedule(nextDelay);
      }
    }
    return resultBuilder.build();
  }

  private void start() {
    if (workflowState.start()) {
      schedule(Duration.ZERO);
    }
  }

  private void stop() {
    final FanoutInbox stoppedInbox;
    synchronized (this) {
      workflowState.stop();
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
      return HubFeedReader.IDLE_INTERVAL;
    }
    return Objects.requireNonNull(reader).step(resultBuilder, openInbox);
  }

  /**
   * Opens the inbox once, unless processing stopped during the cycle; returns it. An event that a
   * previous inbox delivered is dropped, as closing that inbox canceled its delivery; the new inbox
   * delivers it again.
   */
  private synchronized @Nullable FanoutInbox openInbox() {
    if (!workflowState.isInProcessingLoop()) {
      return null;
    }
    if (inbox == null) {
      final var currentReader = Objects.requireNonNull(reader);
      final var opened = fanoutFactory.inbox(target);
      try {
        opened.start(startState());
      } catch (final RuntimeException e) {
        opened.close();
        throw e;
      }
      inbox = opened;
      currentReader.reset();
    }
    return inbox;
  }

  /**
   * Where the feed continues: after the last event that this scheduler answered, or after the last
   * Hub event that the engine finished, whichever is later. A new leader only has the latter, so it
   * answers a management status after that Hub event again.
   */
  private ClientState startState() {
    final var lastFinished = Objects.requireNonNull(hubEventState).getLastFinished();
    final var stored =
        new ClientState(
            lastFinished.map(HubEvent::seqNo).orElse(0L),
            lastFinished.flatMap(HubReports::of).orElse(null));
    return Objects.requireNonNull(reader)
        .answered()
        .filter(answered -> answered.lastSequence() >= stored.lastSequence())
        .orElse(stored);
  }

  private void schedule(final Duration delay) {
    Objects.requireNonNull(processingContext)
        .getScheduleService()
        .runDelayedAsync(delay, this::runCycle, AsyncTaskGroup.HUB);
  }
}
