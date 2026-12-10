/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.FeedDelivery;
import io.camunda.fanout.client.ManagementStatusEvent;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.FollowUpCommandMetadata;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends the change sets from Hub to the engine as policy updates, one at a time, and reports each
 * one back once the engine finished it. It is a state machine: each {@link #step} runs one step of
 * the current {@link Phase}, which gives the next phase and the delay until the next step.
 *
 * <ol>
 *   <li>{@link AwaitingMessage}: peeks at the inbox. A change set that arrived is split into the
 *       chunks of an update, or rejected if that is not possible. A management status is only
 *       acknowledged.
 *   <li>{@link Received}: reports the change set at once if the engine already finished it; waits
 *       while an update is open; rejects it if a chunk does not fit into an empty batch, before any
 *       chunk is written; otherwise starts writing.
 *   <li>{@link Writing}: writes as many chunks as fit into one batch; the rest follow in the next
 *       step, at once.
 *   <li>{@link Rejecting}: writes the {@code REJECT} command for a change set the engine cannot
 *       write as an update, once no update is open.
 *   <li>{@link AwaitingOutcome}: polls the Hub event state until the engine finished the change
 *       set, and reports it.
 * </ol>
 *
 * <p>The Hub event state holds how far the engine handled each change set, by its Hub sequence. An
 * applied or rejected change set is reported. An update that failed, or was canceled, is written
 * again under a new update ID after {@link #FAILED_RETRY_DELAY}, without a report; the inbox keeps
 * the delivery until it is answered. The state does not tell which attempt failed, so the sender
 * counts a failure only once it saw its own update open. An update that is never seen open, as the
 * engine rejected its chunks or failed it between two polls, is written again after {@link
 * #SENT_UPDATE_TIMEOUT}.
 *
 * <p>The state may hold records that are not committed yet, so a report can reach Hub before its
 * change set is committed. If the leader changes in between, the new leader starts from the last
 * change set it has finished, receives the change set again, and reports it once more; applying it
 * is deterministic, so the report is the same.
 *
 * <p>The sender is not thread-safe; it must be used from one thread at a time.
 */
@NullMarked
final class HubPolicyUpdateSender {

  /** How long until the next step looks at the inbox or the state again, when nothing changed. */
  static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

  /** How long an update the sender wrote may stay unseen before it is written again. */
  static final Duration SENT_UPDATE_TIMEOUT = Duration.ofSeconds(30);

  /**
   * How long to wait before writing a change set again whose update failed. The engine fails an
   * update only if its chunks do not fit together, which the sender causes, so the next attempt may
   * fail the same way; the wait keeps it from filling the log.
   */
  static final Duration FAILED_RETRY_DELAY = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(HubPolicyUpdateSender.class);
  private static final Phase AWAITING_MESSAGE = new AwaitingMessage();

  private final HubEventState hubEventState;
  private final PolicyUpdateState policyUpdateState;
  private final PolicyChangeSetSplitter splitter;
  private final InstantSource clock;
  private final Supplier<String> updateIds;

  private Phase phase = AWAITING_MESSAGE;

  /** The last event that this sender answered, with the last report it sent; null before. */
  private @Nullable ClientState answered;

  HubPolicyUpdateSender(
      final HubEventState hubEventState,
      final PolicyUpdateState policyUpdateState,
      final PolicyChangeSetSplitter splitter,
      final InstantSource clock,
      final Supplier<String> updateIds) {
    this.hubEventState = hubEventState;
    this.policyUpdateState = policyUpdateState;
    this.splitter = splitter;
    this.clock = clock;
    this.updateIds = updateIds;
  }

  /**
   * Runs one step of the current phase.
   *
   * @param resultBuilder where to write the commands of the update
   * @param inbox where to take the change sets from
   * @return how long to wait until the next step
   */
  Duration step(final TaskResultBuilder resultBuilder, final FanoutInbox inbox) {
    final var step =
        switch (phase) {
          case AwaitingMessage() -> awaitMessage(inbox);
          case final Received received -> startWriting(resultBuilder, received);
          case final Writing writing -> write(resultBuilder, writing);
          case final Rejecting rejecting -> reject(resultBuilder, rejecting);
          case final AwaitingOutcome awaiting -> awaitOutcome(awaiting);
        };
    phase = step.next();
    return step.delay();
  }

  /**
   * The last event that this sender answered, with the last report it sent; empty before the first
   * answer. It is ahead of the Hub event state after a management status, which the state does not
   * keep.
   */
  Optional<ClientState> answered() {
    return Optional.ofNullable(answered);
  }

  /**
   * Drops the current change set without a report, and waits for the next delivery. An inbox keeps
   * an unanswered delivery, and a new inbox delivers it again.
   */
  void reset() {
    phase = AWAITING_MESSAGE;
  }

  private Step awaitMessage(final FanoutInbox inbox) {
    final var delivery = inbox.peek();
    if (delivery.isEmpty()) {
      return new Step(AWAITING_MESSAGE, POLL_INTERVAL);
    }
    return switch (delivery.get().event()) {
      case final PolicyChangeSetEvent event -> receive(new Delivered(delivery.get(), event));
      case final ManagementStatusEvent event -> acknowledge(delivery.get(), event);
    };
  }

  /** Acknowledges a management status; partition 1 does not act on it yet. */
  private Step acknowledge(final FeedDelivery delivery, final ManagementStatusEvent event) {
    LOG.debug("Acknowledge management status with Hub sequence {}", event.sequence());
    delivery.acknowledge();
    answered =
        new ClientState(event.sequence(), answered().map(ClientState::lastReport).orElse(null));
    return new Step(AWAITING_MESSAGE, Duration.ZERO);
  }

  /** Splits the change set into the chunks of an update, or rejects it if that is not possible. */
  private Step receive(final Delivered message) {
    final var updateId = updateIds.get();
    final var chunks = splitter.split(message.event().payload(), message.seqNo(), updateId);
    if (chunks.isLeft()) {
      return startRejecting(message, updateId, chunks.getLeft());
    }
    return new Step(new Received(message, chunks.get()), Duration.ZERO);
  }

  private Step startWriting(final TaskResultBuilder resultBuilder, final Received received) {
    final var message = received.message();
    final var finished = finishedEvent(message.seqNo());
    if (finished.isPresent()) {
      return report(message, finished.get());
    }

    if (policyUpdateState.getOpenUpdate().isPresent()) {
      // wait until the open update ends; if it is an earlier attempt at this change set, the change
      // set is then finished, and reported instead of written again
      return new Step(received, POLL_INTERVAL);
    }

    // the batch is still empty here; once a chunk is written, the update can no longer be rejected
    // without leaving the engine with an open update that never gets its missing chunks
    final var tooLarge = firstChunkTooLargeForABatch(resultBuilder, received.chunks());
    if (tooLarge.isPresent()) {
      return startRejecting(
          message,
          received.updateId(),
          "Chunk %d of policy update '%s' is too large to be written"
              .formatted(tooLarge.get(), received.updateId()));
    }

    return write(resultBuilder, new Writing(received, 0, now() + SENT_UPDATE_TIMEOUT.toMillis()));
  }

  private static Optional<Integer> firstChunkTooLargeForABatch(
      final TaskResultBuilder emptyBatch, final List<PolicyUpdateRecord> chunks) {
    for (int index = 0; index < chunks.size(); index++) {
      if (!emptyBatch.canAppendRecords(
          List.of(chunks.get(index)), FollowUpCommandMetadata.empty())) {
        return Optional.of(index);
      }
    }
    return Optional.empty();
  }

  private Step write(final TaskResultBuilder resultBuilder, final Writing writing) {
    final var update = writing.update();
    final var chunks = update.chunks();
    int next = writing.nextChunk();
    while (next < chunks.size()) {
      if (!resultBuilder.appendCommandRecord(PolicyUpdateIntent.APPEND_CHUNK, chunks.get(next))) {
        if (next == writing.nextChunk()) {
          // startWriting checked that every chunk fits into an empty batch; rejecting now would
          // leave the chunks written so far open in the engine, so keep trying
          LOG.error(
              "Chunk {} of policy update '{}' does not fit into an empty batch; retrying in {}",
              next,
              update.updateId(),
              POLL_INTERVAL);
          return new Step(writing, POLL_INTERVAL);
        }
        return new Step(new Writing(update, next, writing.giveUpAt()), Duration.ZERO);
      }
      next++;
    }
    return new Step(
        new AwaitingOutcome(update.message(), update.updateId(), writing.giveUpAt(), false),
        POLL_INTERVAL);
  }

  private Step startRejecting(final Delivered message, final String updateId, final String reason) {
    final var changeSet = message.event().payload();
    final var reject =
        new PolicyUpdateRecord()
            .setPolicyId(changeSet.policyId())
            .setBasePolicyVersion(changeSet.basePolicyVersion())
            .setPolicyVersion(changeSet.policyVersion())
            .setSeqNo(message.seqNo())
            .setUpdateId(updateId)
            .setErrorMessage(reason);
    return new Step(new Rejecting(message, reject), Duration.ZERO);
  }

  /** Writes the command that finishes the change set as rejected, once no update is open. */
  private Step reject(final TaskResultBuilder resultBuilder, final Rejecting rejecting) {
    final var message = rejecting.message();
    final var finished = finishedEvent(message.seqNo());
    if (finished.isPresent()) {
      return report(message, finished.get());
    }
    if (policyUpdateState.getOpenUpdate().isPresent()) {
      // the engine rejects the command while an update is open
      return new Step(rejecting, POLL_INTERVAL);
    }

    final var reject = rejecting.reject();
    if (!resultBuilder.appendCommandRecord(PolicyUpdateIntent.REJECT, reject)) {
      LOG.error(
          "Command to reject Hub sequence {} does not fit into an empty batch; retrying in {}",
          message.seqNo(),
          POLL_INTERVAL);
      return new Step(rejecting, POLL_INTERVAL);
    }
    LOG.warn("Reject Hub sequence {}: {}", message.seqNo(), reject.getErrorMessage());
    return new Step(
        new AwaitingOutcome(message, null, now() + SENT_UPDATE_TIMEOUT.toMillis(), false),
        POLL_INTERVAL);
  }

  private Step awaitOutcome(final AwaitingOutcome awaiting) {
    final var message = awaiting.message();
    final var event = event(message.seqNo());
    if (event.isPresent() && event.get().status().isFinished()) {
      return report(message, event.get());
    }

    final var updateId = awaiting.updateId();
    final boolean seenOpen =
        awaiting.seenOpen()
            || (updateId != null
                && policyUpdateState
                    .getOpenUpdate()
                    .filter(open -> open.getUpdate().getUpdateId().equals(updateId))
                    .isPresent());
    if (seenOpen && event.isPresent() && isFailed(event.get().status())) {
      LOG.warn(
          "Policy update of Hub sequence {} ended as {}; write it again in {}: {}",
          message.seqNo(),
          event.get().status(),
          FAILED_RETRY_DELAY,
          event.get().reason());
      return new Step(AWAITING_MESSAGE, FAILED_RETRY_DELAY);
    }
    if (!seenOpen && now() >= awaiting.giveUpAt()) {
      LOG.warn(
          "Hub sequence {} is not finished within {}; write it again",
          message.seqNo(),
          SENT_UPDATE_TIMEOUT);
      return new Step(AWAITING_MESSAGE, Duration.ZERO);
    }
    return new Step(
        new AwaitingOutcome(message, updateId, awaiting.giveUpAt(), seenOpen), POLL_INTERVAL);
  }

  private static boolean isFailed(final HubEventStatus status) {
    return status == HubEventStatus.ERROR || status == HubEventStatus.CANCELED;
  }

  /** Reports the finished change set, which lets the next delivery in. */
  private Step report(final Delivered message, final HubEvent finished) {
    if (finished.status() == HubEventStatus.REJECTED) {
      LOG.warn("Report Hub sequence {} as rejected: {}", message.seqNo(), finished.reason());
    }
    final var report = HubReports.of(finished).orElseThrow();
    message.delivery().respond(report);
    answered = new ClientState(message.seqNo(), report);
    return new Step(AWAITING_MESSAGE, Duration.ZERO);
  }

  /** The Hub event of the sequence, if the engine received it and still stores it. */
  private Optional<HubEvent> event(final long seqNo) {
    return hubEventState
        .getLast()
        .filter(event -> event.seqNo() == seqNo)
        .or(() -> hubEventState.getLastFinished().filter(event -> event.seqNo() == seqNo));
  }

  private Optional<HubEvent> finishedEvent(final long seqNo) {
    return event(seqNo).filter(event -> event.status().isFinished());
  }

  private long now() {
    return clock.millis();
  }

  /** What the sender does with the current change set; see the class documentation. */
  sealed interface Phase {}

  /** No change set is delivered, or the last one is reported. */
  record AwaitingMessage() implements Phase {}

  /**
   * A change set is delivered and split into the chunks of an update; none of them is written yet.
   *
   * @param message the change set, which is reported once the engine finished it
   * @param chunks the chunks of the update in index order
   */
  record Received(Delivered message, List<PolicyUpdateRecord> chunks) implements Phase {

    String updateId() {
      return chunks.getFirst().getUpdateId();
    }
  }

  /**
   * Some chunks of the update are written.
   *
   * @param update the update
   * @param nextChunk the index of the next chunk to write
   * @param giveUpAt when to write the update again if it is still not seen open, in clock millis
   */
  record Writing(Received update, int nextChunk, long giveUpAt) implements Phase {}

  /**
   * A change set the engine cannot write as an update; the command that rejects it is still to be
   * written.
   *
   * @param message the change set
   * @param reject the command that rejects it, with the reason
   */
  record Rejecting(Delivered message, PolicyUpdateRecord reject) implements Phase {}

  /**
   * Everything for the change set is written; the sender waits until the engine finished it.
   *
   * @param message the change set
   * @param updateId the ID of the update the sender wrote; {@code null} for a rejection
   * @param giveUpAt when to write the change set again if it is still not finished and its update
   *     was never seen open, in clock millis
   * @param seenOpen whether the update was seen open; only then a failure counts as its own
   */
  record AwaitingOutcome(
      Delivered message, @Nullable String updateId, long giveUpAt, boolean seenOpen)
      implements Phase {}

  /**
   * A change set the inbox delivered, which stays open until the sender answers it.
   *
   * @param delivery where to answer it
   * @param event the change set with its Hub sequence
   */
  record Delivered(FeedDelivery delivery, PolicyChangeSetEvent event) {

    long seqNo() {
      return event.sequence();
    }
  }

  /** The phase of the next cycle, and how long to wait for it. */
  private record Step(Phase next, Duration delay) {}
}
