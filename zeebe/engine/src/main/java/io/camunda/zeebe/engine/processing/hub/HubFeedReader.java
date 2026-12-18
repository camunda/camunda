/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.FeedDelivery;
import io.camunda.fanout.client.ManagementStatusEvent;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the Hub feed one event at a time, and answers each event before it takes the next. An event
 * that the engine handles goes to the {@link HubEventHandler} of its type, and is answered with the
 * report of the handler once the engine ended it. A management status is only acknowledged.
 *
 * <p>Each {@link #step} either takes the next delivery from the inbox, or runs one step of the task
 * that handles the current event.
 *
 * <p>The states of the reader, with the calls that change them:
 *
 * <pre>{@code
 *        peek(): a change set; handler.start(event)
 * IDLE ------------------------------------------------------> HANDLING
 *  ^ ^                                                           |  |
 *  | +------- task.step(): a report; delivery.respond() ---------+  |
 *  +--------- reset() ---------------------------------------------+
 *
 * IDLE: no current event. HANDLING: the current delivery and the task of its handler.
 * IDLE stays on peek() with nothing, and steps again after IDLE_INTERVAL, or
 *   with a management status, which it acknowledges.
 * HANDLING stays on task.step(): no report. Every step that took or handled an
 *   event is followed after WORKING_INTERVAL.
 * }</pre>
 *
 * <p>The reader is not thread-safe; it must be used from one thread at a time.
 */
@NullMarked
final class HubFeedReader {

  /** How long until the next step, after a step that took or handled an event. */
  static final Duration WORKING_INTERVAL = Duration.ofMillis(100);

  /** How long until the next step looks into the inbox again, after it had no delivery. */
  static final Duration IDLE_INTERVAL = Duration.ofSeconds(1);

  private static final Logger LOG = LoggerFactory.getLogger(HubFeedReader.class);

  private final HubEventHandler<PolicyChangeSetEvent> policyChangeSets;

  /** The event being handled; null while the reader waits for a delivery. */
  private @Nullable CurrentDelivery current;

  /** The last event that this reader answered, with the last report it sent; null before. */
  private @Nullable ClientState answered;

  HubFeedReader(final HubEventHandler<PolicyChangeSetEvent> policyChangeSets) {
    this.policyChangeSets = policyChangeSets;
  }

  /**
   * Runs one step: takes the next delivery, or runs one step of the task of the current event.
   *
   * @param resultBuilder where to write the commands of the step
   * @param inbox where to take the events from
   * @return how long to wait until the next step
   */
  Duration step(final TaskResultBuilder resultBuilder, final FanoutInbox inbox) {
    final var localCurrent = current;
    if (localCurrent == null) {
      return takeNext(inbox);
    }
    localCurrent
        .task()
        .step(resultBuilder)
        .ifPresent(
            report -> {
              localCurrent.delivery().respond(report);
              answered = new ClientState(localCurrent.delivery().event().sequence(), report);
              current = null;
            });
    return WORKING_INTERVAL;
  }

  /**
   * The last event that this reader answered, with the last report it sent; empty before the first
   * answer. It is ahead of the Hub event state after a management status, which the state does not
   * keep.
   */
  Optional<ClientState> answered() {
    return Optional.ofNullable(answered);
  }

  /**
   * Drops the current event without an answer, and waits for the next delivery. An inbox keeps an
   * unanswered delivery, and a new inbox delivers it again.
   */
  void reset() {
    current = null;
  }

  private Duration takeNext(final FanoutInbox inbox) {
    final var delivery = inbox.peek();
    if (delivery.isEmpty()) {
      return IDLE_INTERVAL;
    }
    switch (delivery.get().event()) {
      case final PolicyChangeSetEvent event ->
          current = new CurrentDelivery(delivery.get(), policyChangeSets.start(event));
      case final ManagementStatusEvent event -> acknowledge(delivery.get(), event);
    }
    return WORKING_INTERVAL;
  }

  /** Acknowledges a management status; partition 1 does not act on it yet. */
  private void acknowledge(final FeedDelivery delivery, final ManagementStatusEvent event) {
    LOG.debug("Acknowledge management status with Hub sequence {}", event.sequence());
    delivery.acknowledge();
    answered =
        new ClientState(event.sequence(), answered().map(ClientState::lastReport).orElse(null));
  }

  /**
   * An event that the inbox delivered, and the task that handles it.
   *
   * @param delivery where to answer the event; the inbox keeps it until then
   * @param task the task of the handler of its type
   */
  private record CurrentDelivery(FeedDelivery delivery, HubEventHandler.Task task) {}
}
