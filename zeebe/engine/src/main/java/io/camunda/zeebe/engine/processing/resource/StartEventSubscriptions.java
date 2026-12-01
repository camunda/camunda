/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.resource;

import static io.camunda.zeebe.engine.state.instance.TimerInstance.NO_ELEMENT_INSTANCE;
import static io.camunda.zeebe.protocol.Protocol.DEPLOYMENT_PARTITION;

import io.camunda.zeebe.engine.processing.common.CatchEventBehavior;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor.EvaluationException;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.StartEventSubscriptionManager;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCatchEventElement;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.model.bpmn.util.time.Timer;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;

public final class StartEventSubscriptions {

  private final int partitionId;
  private final ExpressionProcessor expressionProcessor;
  private final CatchEventBehavior catchEventBehavior;
  private final StartEventSubscriptionManager startEventSubscriptionManager;

  public StartEventSubscriptions(
      final int partitionId,
      final ExpressionProcessor expressionProcessor,
      final CatchEventBehavior catchEventBehavior,
      final StartEventSubscriptionManager startEventSubscriptionManager) {
    this.partitionId = partitionId;
    this.expressionProcessor = expressionProcessor;
    this.catchEventBehavior = catchEventBehavior;
    this.startEventSubscriptionManager = startEventSubscriptionManager;
  }

  public void resubscribeToStartEvents(final DeployedProcess deployedProcess) {
    if (deployedProcess == null) {
      return;
    }

    final var process = deployedProcess.getProcess();
    // Timer start events only exist on the deployment partition. Every partition runs this when a
    // deletion is distributed, so creating them elsewhere starts one instance per partition.
    if (partitionId == DEPLOYMENT_PARTITION && process.hasTimerStartEvent()) {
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

    startEventSubscriptionManager.openStartEventSubscriptions(deployedProcess);
  }
}
