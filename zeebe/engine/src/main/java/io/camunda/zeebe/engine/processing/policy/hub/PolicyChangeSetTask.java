/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.zeebe.engine.processing.hub.HubEventHandler.Task;
import io.camunda.zeebe.engine.processing.hub.HubReports;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes one policy change set as a policy update, or rejects it, and reports it once the engine
 * finished it. The task is a state machine: each step runs the current {@link Phase}, which decides
 * the next phase. The {@link PolicyChangeSetHandler} decides the first phase.
 *
 * <p>The phases of a task, and how its steps end:
 *
 * <pre>{@code
 *              handler: split the change set into the chunks of one update
 *                         |                                            |
 *                         | split                                      | cannot be split
 *                         v                                            v
 *            +-------------------------+                  +-------------------------+
 *            | Received                |                  | Rejecting               |
 *            | waits while another     |                  | waits while an update   |
 *            | update is open          |                  | is open                 |
 *            +-------------------------+                  +-------------------------+
 *                         |                                            |
 *                         | no update is open                          | REJECT written
 *                         v                                            |
 *            +-------------------------+                               |
 *  more  +-->| Writing                 |                               |
 *  chunks|   | writes one full batch   |                               |
 *        +---| of chunks per step      |                               |
 *            +-------------------------+                               |
 *                         |                                            |
 *                         | last chunk appended                        |
 *                         v                                            v
 *            +--------------------------------------------------------------------+
 *            | AwaitingOutcome                                                    |
 *            | polls the Hub event until the engine finished it                   |
 *            +--------------------------------------------------------------------+
 *                         |                                            |
 *                         | APPLIED or REJECTED                        | own update discarded
 *                         v                                            v (ERROR or CANCELED)
 *                 Completed                                     starts over: the handler
 *                                                               splits again under a new
 *                                                               update ID, back to Received
 *                                                               or Rejecting
 *
 * Received and Rejecting complete at once if the Hub event is already finished.
 * }</pre>
 *
 * <ol>
 *   <li>{@link Received}: reports the change set at once if the engine already finished it; waits
 *       while an update is open; otherwise starts writing.
 *   <li>{@link Writing}: writes as many chunks as fit into one batch; the rest follow in the next
 *       steps.
 *   <li>{@link Rejecting}: writes the {@code REJECT} command for a change set the engine cannot
 *       write as an update, once no update is open.
 *   <li>{@link AwaitingOutcome}: polls the Hub event state until the engine finished the change
 *       set, and reports it; starts over if the engine discarded the update of the task.
 *   <li>{@link Completed}: the task is done; it reports how the engine finished the change set.
 * </ol>
 *
 * <p>Every chunk is written once. The Hub event state holds how far the engine handled each change
 * set, by its Hub sequence. An applied or rejected change set is reported. If the engine discards
 * the update the task wrote, as it failed or was canceled, the task starts over: the handler splits
 * the change set again under a new update ID, and Hub's sequence does not move. The Hub event does
 * not tell which attempt failed, so the task compares its update ID with the one the policy update
 * state discarded last; a failure of an earlier attempt is not its own. The new attempt starts in
 * the next step, without backoff: an update that the engine fails on every attempt is written again
 * and logged a few times a second, while Hub's sequence does not move. Since #72925, only an
 * unexpected engine error fails an update.
 *
 * <p>The state may hold records that are not committed yet, so a report can reach Hub before its
 * change set is committed. If the leader changes in between, the new leader starts from the last
 * change set it has finished, receives the change set again, and reports it once more; applying it
 * is deterministic, so the report is the same.
 *
 * <p>A task that is dropped while its update is open but not complete, or while its chunks are not
 * processed yet, leaves the next task of the change set waiting: that task waits for the open
 * update to end, or for the outcome of chunks that never arrive. A task is dropped on a pause and
 * resume, a failed cycle, a leader change, or a write lost under backpressure. Nothing cancels such
 * an update yet.
 */
@NullMarked
final class PolicyChangeSetTask implements Task {

  private static final Logger LOG = LoggerFactory.getLogger(PolicyChangeSetTask.class);

  private final ChangeSetContext context;
  private Phase phase;

  PolicyChangeSetTask(final ChangeSetContext context, final Phase first) {
    this.context = context;
    phase = first;
  }

  @Override
  public Optional<ApplyReportV1> step(final TaskResultBuilder resultBuilder) {
    phase = phase.next(context, resultBuilder);
    if (!(phase instanceof final Completed completed)) {
      return Optional.empty();
    }
    final var finished = completed.finished();
    if (finished.status() == HubEventStatus.REJECTED) {
      LOG.warn("Report Hub sequence {} as rejected: {}", finished.seqNo(), finished.reason());
    }
    return HubReports.of(finished);
  }

  /**
   * A change set is delivered and split into the chunks of an update; none of them is written yet.
   *
   * @param event the change set, which is reported once the engine finished it
   * @param chunks the chunks of the update in index order
   */
  record Received(PolicyChangeSetEvent event, List<PolicyUpdateRecord> chunks) implements Phase {

    String updateId() {
      return chunks.getFirst().getUpdateId();
    }

    @Override
    public Phase next(final ChangeSetContext context, final TaskResultBuilder resultBuilder) {
      final var finished = context.findFinishedHubEvent(event.sequence());
      if (finished.isPresent()) {
        return new Completed(finished.get());
      }

      if (context.isUpdateOpen()) {
        // wait until the open update ends; if it is an earlier attempt at this change set, the
        // change set is then finished, and reported instead of written again
        return this;
      }

      return new Writing(this, 0).next(context, resultBuilder);
    }
  }

  /**
   * Some chunks of the update are written.
   *
   * @param update the update
   * @param nextChunk the index of the next chunk to write
   */
  record Writing(Received update, int nextChunk) implements Phase {

    @Override
    public Phase next(final ChangeSetContext context, final TaskResultBuilder resultBuilder) {
      final var chunks = update.chunks();
      int next = nextChunk;
      while (next < chunks.size()) {
        if (!resultBuilder.appendCommandRecord(PolicyUpdateIntent.APPEND_CHUNK, chunks.get(next))) {
          return new Writing(update, next);
        }
        next++;
      }
      return new AwaitingOutcome(update.event(), update.updateId());
    }
  }

  /**
   * A change set the engine cannot write as an update; the command that rejects it is still to be
   * written.
   *
   * @param event the change set
   * @param updateId the ID that names the attempt
   * @param reason why the engine cannot write it
   */
  record Rejecting(PolicyChangeSetEvent event, String updateId, String reason) implements Phase {

    /** Writes the command that finishes the change set as rejected, once no update is open. */
    @Override
    public Phase next(final ChangeSetContext context, final TaskResultBuilder resultBuilder) {
      final var finished = context.findFinishedHubEvent(event.sequence());
      if (finished.isPresent()) {
        return new Completed(finished.get());
      }
      if (context.isUpdateOpen()) {
        // the engine rejects the command while an update is open
        return this;
      }

      final var changeSet = event.payload();
      final var reject =
          new PolicyUpdateRecord()
              .setPolicyId(changeSet.policyId())
              .setBasePolicyVersion(changeSet.basePolicyVersion())
              .setPolicyVersion(changeSet.policyVersion())
              .setSeqNo(event.sequence())
              .setUpdateId(updateId)
              .setErrorMessage(reason);
      if (!resultBuilder.appendCommandRecord(PolicyUpdateIntent.REJECT, reject)) {
        return this;
      }
      LOG.debug("Reject Hub sequence {}: {}", event.sequence(), reason);
      return new AwaitingOutcome(event, null);
    }
  }

  /**
   * Everything for the change set is written; the task waits until the engine finished it.
   *
   * @param event the change set
   * @param updateId the ID of the update the task wrote; {@code null} for a rejection
   */
  record AwaitingOutcome(PolicyChangeSetEvent event, @Nullable String updateId) implements Phase {

    @Override
    public Phase next(final ChangeSetContext context, final TaskResultBuilder resultBuilder) {
      final var seqNo = event.sequence();
      final var hubEvent = context.findHubEvent(seqNo);
      if (hubEvent.isPresent() && hubEvent.get().status().isFinished()) {
        return new Completed(hubEvent.get());
      }

      if (updateId != null && context.wasDiscardedInLastRun(updateId)) {
        LOG.warn(
            "Policy update '{}' of Hub sequence {} is discarded; handle it again: {}",
            updateId,
            seqNo,
            hubEvent.map(HubEvent::reason).orElse(null));
        return context.newAttempt().apply(event);
      }
      return this;
    }
  }

  /**
   * The engine finished the change set; the task is done, and reports it.
   *
   * @param finished the Hub event of the change set, applied or rejected
   */
  record Completed(HubEvent finished) implements Phase {

    Completed {
      if (!finished.status().isFinished()) {
        throw new IllegalArgumentException(
            "Expected a finished Hub event, but sequence %d is %s"
                .formatted(finished.seqNo(), finished.status()));
      }
    }

    @Override
    public Phase next(final ChangeSetContext context, final TaskResultBuilder resultBuilder) {
      throw new IllegalStateException("The task is done");
    }
  }

  /** What a task does with its change set; see the class documentation. */
  sealed interface Phase permits Received, Writing, Rejecting, AwaitingOutcome, Completed {

    /**
     * Runs one step of the phase.
     *
     * @param context the state the phase reads
     * @param resultBuilder where to write the commands of the step; it is empty
     * @return the next phase; {@link Completed} once the task is done
     */
    Phase next(ChangeSetContext context, TaskResultBuilder resultBuilder);
  }
}
