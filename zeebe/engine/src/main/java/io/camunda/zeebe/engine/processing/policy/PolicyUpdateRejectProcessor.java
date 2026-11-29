/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.SideEffectWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import org.jspecify.annotations.NullMarked;

/**
 * Rejects a Hub policy change set that the Hub scheduler cannot write as a policy update, for
 * example because it cannot be split into chunks. Nothing of it is buffered, so the processor only
 * writes {@code REJECTED} with the reason. Unlike a failed update, which may be tried again, this
 * finishes the Hub event as rejected, so a new leader neither receives it again nor rejects it with
 * another reason; and once the event is committed in the log, partition 1 tells the {@link
 * PolicyUpdateOutcomeListener}, which reports it to Hub.
 *
 * <p>The command is rejected if its Hub event is finished already, or if an update is open, since
 * the scheduler writes it only while no update is open.
 *
 * <p>The processor checks no user authorization; see {@link PolicyUpdateGuard}.
 */
@ExcludeAuthorizationCheck
@NullMarked
public final class PolicyUpdateRejectProcessor implements TypedRecordProcessor<PolicyUpdateRecord> {

  private final PolicyUpdateState policyUpdateState;
  private final HubEventState hubEventState;
  private final KeyGenerator keyGenerator;
  private final StateWriter stateWriter;
  private final TypedRejectionWriter rejectionWriter;
  private final SideEffectWriter sideEffectWriter;
  private final PolicyUpdateOutcomeListener outcomeListener;

  public PolicyUpdateRejectProcessor(
      final PolicyUpdateState policyUpdateState,
      final HubEventState hubEventState,
      final KeyGenerator keyGenerator,
      final Writers writers,
      final PolicyUpdateOutcomeListener outcomeListener) {
    this.policyUpdateState = policyUpdateState;
    this.hubEventState = hubEventState;
    this.keyGenerator = keyGenerator;
    this.outcomeListener = outcomeListener;
    stateWriter = writers.state();
    rejectionWriter = writers.rejection();
    sideEffectWriter = writers.sideEffect();
  }

  @Override
  public void processRecord(final TypedRecord<PolicyUpdateRecord> command) {
    final var rejection = PolicyUpdateGuard.checkInternal(command);
    if (rejection.isPresent()) {
      rejectionWriter.appendRejection(command, rejection.get().type(), rejection.get().reason());
      return;
    }

    final var reject = command.getValue();
    final long seqNo = reject.getSeqNo();
    final String reason = reject.getErrorMessage();
    if (reason.isEmpty()) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_ARGUMENT,
          "Expected a reason to reject the Hub event with sequence %d, but it has none"
              .formatted(seqNo));
      return;
    }

    final var lastFinished = hubEventState.getLastFinished();
    if (lastFinished.isPresent() && seqNo <= lastFinished.get().seqNo()) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.ALREADY_EXISTS,
          "Expected to reject the Hub event with sequence %d, but the Hub event with sequence %d is already %s"
              .formatted(seqNo, lastFinished.get().seqNo(), lastFinished.get().status()));
      return;
    }

    final var openUpdate = policyUpdateState.getOpenUpdate();
    if (openUpdate.isPresent()) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_STATE,
          "Expected no open policy update to reject the Hub event with sequence %d, but policy update '%s' is open"
              .formatted(seqNo, openUpdate.get().getUpdate().getUpdateId()));
      return;
    }

    final var rejected = PolicyUpdateRecords.withoutPolicyData(reject, 0).setErrorMessage(reason);
    stateWriter.appendFollowUpEvent(keyGenerator.nextKey(), PolicyUpdateIntent.REJECTED, rejected);
    final var updateId = reject.getUpdateId();
    sideEffectWriter.appendSideEffect(() -> outcomeListener.onRejected(updateId, seqNo, reason));
  }
}
