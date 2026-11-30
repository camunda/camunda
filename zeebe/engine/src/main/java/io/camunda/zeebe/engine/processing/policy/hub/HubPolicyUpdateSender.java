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
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyUpdateOutcome.Applied;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyUpdateOutcome.Failed;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyUpdateOutcome.Rejected;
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
 * one back once its outcome is committed. It is a state machine: each {@link #step} runs one step
 * of the current {@link Phase}, which gives the next phase and the delay until the next step.
 *
 * <ol>
 *   <li>{@link TakingOver}: only after a leader change, if a previous leader left an update that
 *       still receives chunks. Cancels it before anything else is written; its change set is then
 *       delivered again and written under a new update ID. An update left being applied needs no
 *       phase: its change set is delivered again, and the sender waits while the update is open.
 *   <li>{@link AwaitingMessage}: peeks at the inbox. A change set that arrived is split into the
 *       chunks of an update, or rejected if that is not possible. A management status is only
 *       acknowledged.
 *   <li>{@link Received}: reports the change set at once if its outcome is already known; waits
 *       while another update is open; rejects it if a chunk does not fit into an empty batch,
 *       before any chunk is written; otherwise starts writing.
 *   <li>{@link Writing}: writes as many chunks as fit into one batch; the rest follow in the next
 *       step, at once. It stops writing once the update has an outcome.
 *   <li>{@link Rejecting}: writes the {@code REJECT} command for a change set the engine cannot
 *       write as an update, once no other update is open.
 *   <li>{@link AwaitingOutcome}: reports the outcome once it is committed in the log, or drops the
 *       update if it is not opened in time.
 * </ol>
 *
 * <p>Every report, and every update that is dropped, leads back to {@link AwaitingMessage}. So does
 * a failed update, after {@link #FAILED_RETRY_DELAY}: the engine fails an update only if its chunks
 * do not fit together, which the sender causes, not the change set. Its Hub event is then in {@code
 * ERROR}, not finished, so the sender neither reports nor acknowledges it; the inbox keeps the
 * delivery, and the change set is written again under a new update ID.
 *
 * <p>The outcome is reported only once it is committed in the log: the processors tell {@link
 * PolicyUpdateOutcomes} from post-commit tasks, when an update's version is committed or the update
 * rejected, or failed. So every report is stored as a finished Hub event before it is sent, and a
 * new leader starts after it. The state the sender reads may hold records that are not committed
 * yet, so it never reports from it. It reads the state only to decide when to write: whether
 * another update is open, and whether the update it sent was opened at all. An update that is not
 * opened within {@link #SENT_UPDATE_TIMEOUT} is dropped without a report; the inbox keeps the
 * delivery, so the change set is written again under a new update ID.
 *
 * <p>The sender is not thread-safe; it must be used from one thread at a time.
 */
@NullMarked
final class HubPolicyUpdateSender {

  static final Duration WAIT_INTERVAL = Duration.ofSeconds(1);
  static final Duration SENT_UPDATE_TIMEOUT = Duration.ofSeconds(30);

  /**
   * How long to wait before writing a change set again whose update failed. The sender caused the
   * failure, so the next attempt may fail the same way; the wait keeps it from filling the log.
   */
  static final Duration FAILED_RETRY_DELAY = Duration.ofSeconds(5);

  private static final Logger LOG = LoggerFactory.getLogger(HubPolicyUpdateSender.class);
  private static final Phase AWAITING_MESSAGE = new AwaitingMessage();

  private final PolicyUpdateState policyUpdateState;
  private final PolicyUpdateOutcomes outcomes;
  private final PolicyChangeSetSplitter splitter;
  private final InstantSource clock;
  private final Supplier<String> updateIds;

  private Phase phase = AWAITING_MESSAGE;
  private ClientState answered;

  /**
   * @param answered the last Hub event that is finished and committed, with its report, from which
   *     the first inbox starts
   */
  HubPolicyUpdateSender(
      final PolicyUpdateState policyUpdateState,
      final PolicyUpdateOutcomes outcomes,
      final PolicyChangeSetSplitter splitter,
      final InstantSource clock,
      final Supplier<String> updateIds,
      final ClientState answered) {
    this.policyUpdateState = policyUpdateState;
    this.outcomes = outcomes;
    this.splitter = splitter;
    this.clock = clock;
    this.updateIds = updateIds;
    this.answered = answered;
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
          case final TakingOver takingOver -> takeOver(resultBuilder, takingOver);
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
   * Cancels the update that a previous leader left while it still receives chunks, before anything
   * else is written; see {@link TakingOver}.
   *
   * @param cancel the command that cancels the update
   */
  void takeOver(final PolicyUpdateRecord cancel) {
    phase = new TakingOver(cancel);
  }

  /**
   * Where a new inbox starts: the last Hub event that the sender answered, or that was finished
   * when the stream processor recovered, with its report.
   */
  ClientState answered() {
    return answered;
  }

  /**
   * Drops the current change set without a report, and waits for the next delivery. An inbox keeps
   * an unanswered delivery, and a new inbox delivers it again. A takeover holds no change set yet,
   * so it is kept.
   */
  void reset() {
    if (!(phase instanceof TakingOver)) {
      phase = AWAITING_MESSAGE;
    }
  }

  private Step takeOver(final TaskResultBuilder resultBuilder, final TakingOver takingOver) {
    final var cancel = takingOver.cancel();
    if (!resultBuilder.appendCommandRecord(PolicyUpdateIntent.CANCEL, cancel)) {
      LOG.error(
          "Command to cancel policy update '{}' does not fit into an empty batch; retrying in {}",
          cancel.getUpdateId(),
          WAIT_INTERVAL);
      return new Step(takingOver, WAIT_INTERVAL);
    }
    LOG.info(
        "Cancel policy update '{}' with Hub sequence {}, which a previous leader left buffering",
        cancel.getUpdateId(),
        cancel.getSeqNo());
    return new Step(AWAITING_MESSAGE, WAIT_INTERVAL);
  }

  private Step awaitMessage(final FanoutInbox inbox) {
    final var delivery = inbox.peek();
    if (delivery.isEmpty()) {
      return new Step(AWAITING_MESSAGE, WAIT_INTERVAL);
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
    answered = new ClientState(event.sequence(), answered.lastReport());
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
    final var knownOutcome = outcomes.take(message.seqNo());
    if (knownOutcome.isPresent()) {
      return report(message, knownOutcome.get());
    }

    if (policyUpdateState.getOpenUpdate().isPresent()) {
      // wait until the other update ends; if it is an earlier attempt at this change set, its
      // outcome is then known, and reported instead of writing the change set again
      return new Step(received, WAIT_INTERVAL);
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

    final var writing = new Writing(received, 0, now() + SENT_UPDATE_TIMEOUT.toMillis());
    return write(resultBuilder, writing);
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
    final var knownOutcome = outcomes.take(update.message().seqNo());
    if (knownOutcome.isPresent()) {
      // the engine failed the update while chunks were still to be written; it would reject them
      return report(update.message(), knownOutcome.get());
    }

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
              WAIT_INTERVAL);
          return new Step(writing, WAIT_INTERVAL);
        }
        return new Step(new Writing(update, next, writing.giveUpAt()), Duration.ZERO);
      }
      next++;
    }
    return new Step(
        new AwaitingOutcome(update.message(), update.updateId(), writing.giveUpAt(), false),
        WAIT_INTERVAL);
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

  /**
   * Writes the command that finishes the change set as rejected. The engine stores the rejection
   * like a failed update, and the outcome is reported once it is committed.
   */
  private Step reject(final TaskResultBuilder resultBuilder, final Rejecting rejecting) {
    final var message = rejecting.message();
    final var knownOutcome = outcomes.take(message.seqNo());
    if (knownOutcome.isPresent()) {
      return report(message, knownOutcome.get());
    }
    if (policyUpdateState.getOpenUpdate().isPresent()) {
      // the engine rejects the command while an update is open
      return new Step(rejecting, WAIT_INTERVAL);
    }

    final var reject = rejecting.reject();
    if (!resultBuilder.appendCommandRecord(PolicyUpdateIntent.REJECT, reject)) {
      LOG.error(
          "Command to reject Hub sequence {} does not fit into an empty batch; retrying in {}",
          message.seqNo(),
          WAIT_INTERVAL);
      return new Step(rejecting, WAIT_INTERVAL);
    }
    LOG.warn("Reject Hub sequence {}: {}", message.seqNo(), reject.getErrorMessage());
    return new Step(
        new AwaitingOutcome(message, null, now() + SENT_UPDATE_TIMEOUT.toMillis(), false),
        WAIT_INTERVAL);
  }

  private Step awaitOutcome(final AwaitingOutcome awaiting) {
    final var message = awaiting.message();
    final var outcome = outcomes.take(message.seqNo());
    if (outcome.isPresent()) {
      return report(message, outcome.get());
    }

    final var updateId = awaiting.updateId();
    final boolean seenOpen =
        awaiting.seenOpen()
            || (updateId != null
                && policyUpdateState
                    .getOpenUpdate()
                    .filter(open -> open.getUpdate().getUpdateId().equals(updateId))
                    .isPresent());
    if (!seenOpen && now() >= awaiting.giveUpAt()) {
      LOG.warn(
          "Hub sequence {} has no outcome within {}; write it again",
          message.seqNo(),
          SENT_UPDATE_TIMEOUT);
      return new Step(AWAITING_MESSAGE, Duration.ZERO);
    }
    return new Step(
        new AwaitingOutcome(message, updateId, awaiting.giveUpAt(), seenOpen), WAIT_INTERVAL);
  }

  /**
   * Reports the outcome of the change set, which lets the next delivery in; or, if its update
   * failed, writes the change set again after a while.
   */
  private Step report(final Delivered message, final PolicyUpdateOutcome outcome) {
    return switch (outcome) {
      case Applied() -> respond(message, HubReports.applied(message.seqNo()));
      case Rejected(final String reason) -> {
        LOG.warn("Report Hub sequence {} as rejected: {}", message.seqNo(), reason);
        yield respond(message, HubReports.rejected(message.seqNo(), reason));
      }
      case Failed(final String reason) -> {
        LOG.warn(
            "Policy update of Hub sequence {} failed; write it again in {}: {}",
            message.seqNo(),
            FAILED_RETRY_DELAY,
            reason);
        yield new Step(AWAITING_MESSAGE, FAILED_RETRY_DELAY);
      }
    };
  }

  private Step respond(final Delivered message, final ApplyReportV1 report) {
    message.delivery().respond(report);
    answered = new ClientState(message.seqNo(), report);
    return new Step(AWAITING_MESSAGE, Duration.ZERO);
  }

  private long now() {
    return clock.millis();
  }

  /** What the sender does with the current change set; see the class documentation. */
  sealed interface Phase {}

  /**
   * After a leader change, a previous leader left an update that still receives chunks.
   *
   * @param cancel the command that cancels the update, still to be written
   */
  record TakingOver(PolicyUpdateRecord cancel) implements Phase {}

  /** No change set is delivered, or the last one is reported. */
  record AwaitingMessage() implements Phase {}

  /**
   * A change set is delivered and split into the chunks of an update; none of them is written yet.
   *
   * @param message the change set, which is reported once the update has an outcome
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
   * @param giveUpAt when to drop the update if it is still not opened, in clock millis
   */
  record Writing(Received update, int nextChunk, long giveUpAt) implements Phase {}

  /**
   * A change set that the engine cannot write as an update; the command that rejects it is still to
   * be written.
   *
   * @param message the change set
   * @param reject the command that rejects it, with the reason
   */
  record Rejecting(Delivered message, PolicyUpdateRecord reject) implements Phase {}

  /**
   * Everything for the change set is written; the sender waits until its outcome is committed.
   *
   * @param message the change set
   * @param updateId the ID of the update the sender wrote; {@code null} for a rejection
   * @param giveUpAt when to drop the change set if it still has no outcome and its update was never
   *     opened, in clock millis
   * @param seenOpen whether the update was seen open; one that was is never dropped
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
