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
import io.camunda.fanout.client.FeedDelivery;
import io.camunda.fanout.client.ManagementStatusEvent;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.AsyncTaskGroup;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import io.camunda.zeebe.util.VersionUtil;
import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the Hub feed of a hub-managed physical tenant on the leader of partition 1, and answers
 * each event.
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
 * <p>The scheduler runs in cycles on the {@link AsyncTaskGroup#HUB} actor while partition 1
 * processes. The first cycle opens the inbox of the fan-out client, which reads the feed on a
 * thread of the library and keeps one delivery until it is answered. Each cycle answers at most one
 * delivery. When processing pauses or stops, the inbox is closed; when it resumes, a new inbox
 * starts from the last answered event.
 */
@NullMarked
final class HubUpdateScheduler implements StreamProcessorLifecycleAware {

  /** How long until the next cycle looks into the inbox again, when it had no delivery. */
  static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

  /** How long until the next cycle, after a cycle failed. */
  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(HubUpdateScheduler.class);

  private final FanoutFactory fanoutFactory;
  private final String target;

  private final HubWorkflowState workflowState = new HubWorkflowState();

  private @Nullable ReadonlyStreamProcessorContext processingContext;

  /**
   * Opened by a cycle and taken by the lifecycle, both under the lock of the scheduler. The
   * lifecycle closes it after it releases the lock.
   */
  private @Nullable FanoutInbox inbox;

  /** The last answered event, from which a new inbox starts; used only on the HUB actor. */
  private ClientState answered = new ClientState(0, null);

  HubUpdateScheduler(final FanoutFactory fanoutFactory, final String target) {
    this.fanoutFactory = fanoutFactory;
    this.target = target;
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    if (context.getPartitionId() != Protocol.DEPLOYMENT_PARTITION) {
      return;
    }
    processingContext = context;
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
      nextDelay = cycle();
    } catch (final RuntimeException e) {
      if (workflowState.isInProcessingLoop()) {
        LOG.warn("Failed to answer an event from Hub; retrying in {}", RETRY_DELAY, e);
      } else {
        LOG.debug("Failed to answer an event from Hub after processing stopped", e);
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

  private Duration cycle() {
    final var openInbox = openInbox();
    if (openInbox == null) {
      return POLL_INTERVAL;
    }
    final var delivery = openInbox.peek();
    if (delivery.isEmpty()) {
      return POLL_INTERVAL;
    }
    answer(delivery.get());
    return Duration.ZERO;
  }

  private void answer(final FeedDelivery delivery) {
    switch (delivery.event()) {
      case final PolicyChangeSetEvent event -> {
        final var report = applied(event.sequence());
        delivery.respond(report);
        answered = new ClientState(event.sequence(), report);
      }
      case final ManagementStatusEvent event -> {
        delivery.acknowledge();
        answered = new ClientState(event.sequence(), answered.lastReport());
      }
    }
  }

  /** The report of a change set that partition 1 applied, naming the version of this broker. */
  private static ApplyReportV1 applied(final long seqNo) {
    return new ApplyReportV1(
        seqNo, ApplyResult.APPLIED, null, LifecycleState.MANAGED, VersionUtil.getVersion());
  }

  /**
   * Opens the inbox once, unless processing stopped; returns it. A delivery of a previous inbox is
   * dropped, as closing that inbox canceled it; the new inbox delivers its event again.
   */
  private synchronized @Nullable FanoutInbox openInbox() {
    if (!workflowState.isInProcessingLoop()) {
      return null;
    }
    if (inbox == null) {
      final var opened = fanoutFactory.inbox(target);
      try {
        opened.start(answered);
      } catch (final RuntimeException e) {
        opened.close();
        throw e;
      }
      inbox = opened;
    }
    return inbox;
  }

  private void schedule(final Duration delay) {
    Objects.requireNonNull(processingContext)
        .getScheduleService()
        .runDelayedAsync(delay, this::runCycle, AsyncTaskGroup.HUB);
  }
}
