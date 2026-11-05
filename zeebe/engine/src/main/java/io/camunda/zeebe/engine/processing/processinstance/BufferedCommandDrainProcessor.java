/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalAware;
import io.camunda.zeebe.engine.processing.streamprocessor.SuspensionAware;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessMessageSubscriptionState;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.SuspensionState;
import io.camunda.zeebe.engine.state.immutable.SuspensionState.BufferedCommand;
import io.camunda.zeebe.engine.state.immutable.UserTaskState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.message.ProcessMessageSubscription;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.BufferedCommandRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.stream.api.FollowUpCommandMetadata;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.ArrayDeque;
import java.util.function.Consumer;
import org.jspecify.annotations.NullMarked;

/**
 * Drains buffered commands one per {@code DRAIN} cycle: if one is found, it's drained and another
 * {@code DRAIN} is scheduled unconditionally; the cycle that finds the buffer empty hands off to
 * {@code RESUME_USER_TASKS} instead, to {@link ProcessInstanceResumeUserTasksProcessor}, which
 * resumes the suspended user tasks and then hands off to {@code RESUME_JOBS}, or straight to {@code
 * RESUME_JOBS} if no user task is suspended. {@code DRAIN} is always processed while {@code
 * RESUMING}: gating it would strand the instance there forever. While {@code SUSPENDING} or {@code
 * SUSPENDED} it is rejected, as draining would write buffered commands back to the log before the
 * instance resumes.
 *
 * <p>A cycle that fails to write (e.g. batch size exceeded) halts rather than drops the command:
 * the default error handling rejects {@code DRAIN} without banning the instance, and it stays
 * {@code RESUMING} until a fresh {@code RESUME} restarts the drain (see {@link
 * ProcessInstanceResumeProcessor}).
 */
@ExcludeAuthorizationCheck
@NullMarked
public final class BufferedCommandDrainProcessor
    implements TypedRecordProcessor<BufferedCommandRecord>,
        SuspensionAware<BufferedCommandRecord>,
        StorageOrdinalAware<BufferedCommandRecord> {

  private static final String NOT_RESUMING_MESSAGE =
      "Expected to drain buffered commands of process instance '%d', but it is not resuming.";
  private static final String WAITING_CLOSE_ACKS_MESSAGE =
      "Expected to finish draining process instance '%d', but some message subscriptions are still "
          + "closing — will retry once their delete acknowledgements arrive and buffer their reopen "
          + "commands.";

  private final StateWriter stateWriter;
  private final TypedCommandWriter commandWriter;
  private final TypedRejectionWriter rejectionWriter;
  private final SuspensionState suspensionState;
  private final ElementInstanceState elementInstanceState;
  private final ProcessMessageSubscriptionState processMessageSubscriptionState;
  private final UserTaskState userTaskState;
  private final SuspensionMetrics suspensionMetrics;

  public BufferedCommandDrainProcessor(
      final ProcessingState processingState,
      final Writers writers,
      final SuspensionMetrics suspensionMetrics) {
    stateWriter = writers.state();
    commandWriter = writers.command();
    rejectionWriter = writers.rejection();
    suspensionState = processingState.getSuspensionState();
    elementInstanceState = processingState.getElementInstanceState();
    processMessageSubscriptionState = processingState.getProcessMessageSubscriptionState();
    userTaskState = processingState.getUserTaskState();
    this.suspensionMetrics = suspensionMetrics;
  }

  @Override
  public void processRecord(final TypedRecord<BufferedCommandRecord> command) {
    final var drainValue = command.getValue();
    final long processInstanceKey = drainValue.getProcessInstanceKey();
    // The BUFFERED record and a DRAIN written by the subscription delete-ack path carry no
    // ordinal, so the instance in state is the source and the DRAIN value only the fallback.
    final var processInstance = elementInstanceState.getInstance(processInstanceKey);
    final int storageOrdinal =
        processInstance != null
            ? processInstance.getValue().getStorageOrdinal()
            : drainValue.getStorageOrdinal();

    suspensionState
        .findNextBufferedCommand(processInstanceKey, drainValue.getCommandKey())
        .ifPresentOrElse(
            buffered -> {
              appendBufferedCommand(buffered);
              appendDrainedEvent(buffered, storageOrdinal);
              appendNextDrainCommand(command, buffered.key(), buffered.command(), storageOrdinal);
              suspensionMetrics.commandDrained();
            },
            () -> advanceOrWait(command, drainValue, storageOrdinal));
  }

  /**
   * Buffer drained. If a suspend-driven close is still CLOSING, its ack will restore the manifest
   * and buffer a {@code REOPEN}, so advancing to the next resume step now could finish the resume
   * before that row is re-subscribed; reject and wait (the delete-ack re-triggers a {@code DRAIN}).
   * {@code DRAIN} does not ban on error, so the rejection is a safe terminal record. Otherwise hand
   * off to {@code RESUME_USER_TASKS}, or to {@code RESUME_JOBS} if no user task is suspended.
   *
   * <p>This resume-side wait exists only because suspend completes ({@code SUSPENDED}) while its
   * closes are still in flight, so resume can start with subscriptions still CLOSING. Once #61057
   * introduces a {@code SUSPENDING} state that finishes all closes before writing {@code
   * SUSPENDED}, {@code SUSPENDED} guarantees "all closed" and this gate (and {@link
   * #hasClosingSubscriptions}) can be removed.
   */
  private void advanceOrWait(
      final TypedRecord<BufferedCommandRecord> command,
      final BufferedCommandRecord drainValue,
      final int storageOrdinal) {
    if (hasClosingSubscriptions(drainValue.getProcessInstanceKey())) {
      command.getValue().setStorageOrdinal(storageOrdinal);
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_STATE,
          WAITING_CLOSE_ACKS_MESSAGE.formatted(drainValue.getProcessInstanceKey()));
      return;
    }
    // go straight to RESUME_JOBS when no user task is suspended: each extra cycle gives a drained
    // command more time to end the instance before RESUMED is written (#66736)
    final var nextIntent =
        userTaskState.hasSuspendedUserTasks(drainValue.getProcessInstanceKey())
            ? ProcessInstanceIntent.RESUME_USER_TASKS
            : ProcessInstanceIntent.RESUME_JOBS;
    appendNextResumeStep(drainValue, nextIntent, storageOrdinal);
  }

  /** Read-only BFS over the element-instance tree: reports whether any subscription is CLOSING. */
  private boolean hasClosingSubscriptions(final long processInstanceKey) {
    final boolean[] hasClosing = {false};
    visitTreeSubscriptions(
        processInstanceKey,
        subscription -> {
          if (subscription.isClosing()) {
            hasClosing[0] = true;
          }
        });
    return hasClosing[0];
  }

  private void visitTreeSubscriptions(
      final long processInstanceKey, final Consumer<ProcessMessageSubscription> visitor) {
    final var root = elementInstanceState.getInstance(processInstanceKey);
    if (root == null) {
      return;
    }
    final var queue = new ArrayDeque<ElementInstance>();
    queue.add(root);
    while (!queue.isEmpty()) {
      final var elementInstance = queue.poll();
      processMessageSubscriptionState.visitElementSubscriptions(
          elementInstance.getKey(),
          subscription -> {
            visitor.accept(subscription);
            return true;
          });
      elementInstanceState.getChildren(elementInstance.getKey()).stream()
          .filter(child -> child.getValue().getProcessInstanceKey() == processInstanceKey)
          .forEach(queue::add);
    }
  }

  @Override
  public SuspensionAction onSuspended(final TypedRecord<BufferedCommandRecord> record) {
    return SuspensionAction.REJECT;
  }

  @Override
  public SuspensionAction onResuming(final TypedRecord<BufferedCommandRecord> record) {
    // DRAIN is what ends the suspension: gating it would strand the instance in RESUMING
    return SuspensionAction.PROCESS;
  }

  @Override
  public String rejectionReason(
      final TypedRecord<BufferedCommandRecord> record, final long processInstanceKey) {
    return NOT_RESUMING_MESSAGE.formatted(processInstanceKey);
  }

  @Override
  public void restoreStorageOrdinal(
      final TypedRecord<BufferedCommandRecord> command, final int storageOrdinal) {
    command.getValue().setStorageOrdinal(storageOrdinal);
  }

  /**
   * Writes the buffered command back isolated, so it is processed as if the instance had never been
   * suspended: within the resume's batch it would inherit the resume's metadata, and with a batch
   * operation reference it would no longer count as internal and be rejected while {@code
   * RESUMING}.
   */
  private void appendBufferedCommand(final BufferedCommand buffered) {
    final var value = buffered.command();
    commandWriter.appendIsolatedCommand(
        value.getCommandKey(), value.getIntent(), value.getCommandValue());
  }

  // DRAINED carries no payload: the applier removes the entry by record key, so repeating it would
  // halve the maximum buffered command size for no gain.
  private void appendDrainedEvent(final BufferedCommand buffered, final int storageOrdinal) {
    final var value = buffered.command();
    stateWriter.appendFollowUpEvent(
        buffered.key(),
        BufferedCommandIntent.DRAINED,
        new BufferedCommandRecord()
            .setProcessInstanceKey(value.getProcessInstanceKey())
            .setProcessDefinitionKey(value.getProcessDefinitionKey())
            .setTenantId(value.getTenantId())
            .setCommandKey(value.getCommandKey())
            .setValueType(value.getValueType())
            .setIntent(value.getIntent())
            .setStorageOrdinal(storageOrdinal));
  }

  /**
   * Isolated like the drained command, so it is processed only after the drained command: processed
   * within the current batch, it would run first, and the resume could reach {@code
   * RESUME_USER_TASKS} or {@code RESUME_JOBS} before the drained commands took effect.
   *
   * <p>Unlike the drained command, it keeps the claims of the current {@code DRAIN}: the remaining
   * resume steps inherit them, so {@code RESUMED} is still attributed to whoever resumed the
   * instance.
   */
  private void appendNextDrainCommand(
      final TypedRecord<BufferedCommandRecord> command,
      final long drainedCommandKey,
      final BufferedCommandRecord drainedCommandValue,
      final int storageOrdinal) {
    commandWriter.appendIsolatedCommand(
        drainedCommandValue.getProcessInstanceKey(),
        BufferedCommandIntent.DRAIN,
        new BufferedCommandRecord()
            .setProcessInstanceKey(drainedCommandValue.getProcessInstanceKey())
            .setProcessDefinitionKey(drainedCommandValue.getProcessDefinitionKey())
            .setTenantId(drainedCommandValue.getTenantId())
            .setCommandKey(drainedCommandKey)
            .setStorageOrdinal(storageOrdinal),
        FollowUpCommandMetadata.of(builder -> builder.authInfo(command.getAuthInfo())));
  }

  private void appendNextResumeStep(
      final BufferedCommandRecord drainValue,
      final ProcessInstanceIntent nextIntent,
      final int storageOrdinal) {
    commandWriter.appendFollowUpCommand(
        drainValue.getProcessInstanceKey(),
        nextIntent,
        new ProcessInstanceRecord()
            .setProcessInstanceKey(drainValue.getProcessInstanceKey())
            .setProcessDefinitionKey(drainValue.getProcessDefinitionKey())
            .setTenantId(drainValue.getTenantId())
            .setStorageOrdinal(storageOrdinal));
  }
}
