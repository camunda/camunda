/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment;

import static io.camunda.zeebe.engine.state.instance.TimerInstance.NO_ELEMENT_INSTANCE;
import static io.camunda.zeebe.protocol.Protocol.DEPLOYMENT_PARTITION;

import io.camunda.zeebe.engine.processing.common.CatchEventBehavior;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor.EvaluationException;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCatchEventElement;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.TimerInstanceState;
import io.camunda.zeebe.model.bpmn.util.time.Timer;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.function.Supplier;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Moves the start event subscriptions of a BPMN process ID from the version that held them to the
 * version that holds them now. Nothing carries over: the old owner's subscriptions are closed and
 * the new owner's are opened from its own model, with timers recreated the same way.
 *
 * <p>Message, signal and conditional start events are subscribed on every partition. Timer start
 * events only exist on the deployment partition, so only that partition cancels and creates them.
 */
@NullMarked
public final class StartEventHandover {

  private final int partitionId;
  private final ProcessState processState;
  private final TimerInstanceState timerInstanceState;
  private final ExpressionProcessor expressionProcessor;
  private final CatchEventBehavior catchEventBehavior;
  private final StartEventSubscriptionManager startEventSubscriptionManager;

  public StartEventHandover(
      final int partitionId,
      final ProcessingState processingState,
      final KeyGenerator keyGenerator,
      final StateWriter stateWriter,
      final ExpressionProcessor expressionProcessor,
      final CatchEventBehavior catchEventBehavior) {
    this.partitionId = partitionId;
    processState = processingState.getProcessState();
    timerInstanceState = processingState.getTimerState();
    this.expressionProcessor = expressionProcessor;
    this.catchEventBehavior = catchEventBehavior;
    startEventSubscriptionManager =
        new StartEventSubscriptionManager(processingState, keyGenerator, stateWriter);
  }

  /** The latest active version of the BPMN process ID, the one that holds its start events. */
  public @Nullable DeployedProcess latestActiveVersion(
      final DirectBuffer bpmnProcessId, final String tenantId) {
    return processState.getLatestActiveProcessVersionByProcessId(bpmnProcessId, tenantId);
  }

  /**
   * Runs the state change, then hands the start events of the BPMN process ID over from the version
   * that held them before the change to the version that holds them after it. Callers never see the
   * version in between, and the order of the steps cannot be mixed up.
   */
  public <T> T applyAndHandOver(
      final DirectBuffer bpmnProcessId, final String tenantId, final Supplier<T> stateChange) {
    final var latestBefore = latestActiveVersion(bpmnProcessId, tenantId);
    final T result = stateChange.get();
    handOver(latestBefore, latestActiveVersion(bpmnProcessId, tenantId));
    return result;
  }

  /** Closes the subscriptions of {@code from} and opens those of {@code to}, if they differ. */
  public void handOver(@Nullable final DeployedProcess from, @Nullable final DeployedProcess to) {
    if (from != null && to != null && from.getKey() == to.getKey()) {
      return;
    }
    if (from != null) {
      if (partitionId == DEPLOYMENT_PARTITION) {
        cancelTimers(from);
      }
      startEventSubscriptionManager.closeStartEventSubscriptions(from);
    }
    if (to != null) {
      if (partitionId == DEPLOYMENT_PARTITION) {
        createTimers(to);
      }
      startEventSubscriptionManager.openStartEventSubscriptions(to);
    }
  }

  private void cancelTimers(final DeployedProcess deployedProcess) {
    final var process = deployedProcess.getProcess();
    if (process.hasTimerStartEvent()) {
      timerInstanceState.forEachTimerForElementInstance(
          NO_ELEMENT_INSTANCE,
          timer -> {
            if (timer.getProcessDefinitionKey() == deployedProcess.getKey()) {
              catchEventBehavior.unsubscribeFromTimerEvent(timer);
            }
          });
    }
  }

  private void createTimers(final DeployedProcess deployedProcess) {
    final var process = deployedProcess.getProcess();
    if (process.hasTimerStartEvent()) {
      process.getStartEvents().stream()
          .filter(ExecutableCatchEventElement::isTimer)
          .forEach(
              timerStartEvent -> {
                final Either<Failure, Timer> failureOrTimer =
                    timerStartEvent
                        .getTimerFactory()
                        .apply(
                            expressionProcessor,
                            NO_ELEMENT_INSTANCE,
                            deployedProcess.getTenantId());

                if (failureOrTimer.isLeft()) {
                  throw new EvaluationException(failureOrTimer.getLeft().getMessage());
                }

                catchEventBehavior.subscribeToTimerEvent(
                    NO_ELEMENT_INSTANCE,
                    NO_ELEMENT_INSTANCE,
                    deployedProcess.getKey(),
                    timerStartEvent.getId(),
                    deployedProcess.getTenantId(),
                    NO_ELEMENT_INSTANCE,
                    StorageOrdinalRelated.NOT_ORDINAL_CONTROLLED,
                    BufferUtil.bufferAsString(deployedProcess.getBpmnProcessId()),
                    BpmnElementType.START_EVENT,
                    failureOrTimer.get());
              });
    }
  }
}
