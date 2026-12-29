/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.timer;

import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind;
import io.camunda.zeebe.engine.state.immutable.ExecutionCounterState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.instance.TimerInstance;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import java.util.function.Supplier;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

final class TimerExecutionLimitCheck {
  private final ExecutionCounterState counters;

  TimerExecutionLimitCheck(final ExecutionCounterState counters) {
    this.counters = counters;
  }

  boolean isBlocked(final TimerInstance timer, final Supplier<ProcessState> processState) {
    if (isDefinitionTimer(timer)) {
      return false;
    }
    if (isTargetBlocked(timer.getProcessInstanceKey(), timer.getHandlerNodeId())) {
      return true;
    }
    final var elementType = timer.getElementType();
    if (elementType != BpmnElementType.START_EVENT && elementType != BpmnElementType.UNSPECIFIED) {
      return false;
    }
    final var process =
        processState
            .get()
            .getProcessByKeyAndTenant(timer.getProcessDefinitionKey(), timer.getTenantId());
    // The definition may have been deleted since the scheduler read the timer.
    return process != null
        && isEventSubprocessBlocked(
            timer, process.getProcess().getElementById(timer.getHandlerNodeId()));
  }

  boolean isBlocked(final TimerInstance timer, final ExecutableFlowElement handler) {
    return !isDefinitionTimer(timer)
        && (isTargetBlocked(timer.getProcessInstanceKey(), timer.getHandlerNodeId())
            || isEventSubprocessBlocked(timer, handler));
  }

  private boolean isEventSubprocessBlocked(
      final TimerInstance timer, final @Nullable ExecutableFlowElement handler) {
    if (handler == null || handler.getElementType() != BpmnElementType.START_EVENT) {
      return false;
    }
    final var scope = handler.getFlowScope();
    return scope != null
        && scope.getElementType() == BpmnElementType.EVENT_SUB_PROCESS
        && isTargetBlocked(timer.getProcessInstanceKey(), scope.getId());
  }

  private boolean isTargetBlocked(final long instanceKey, final DirectBuffer elementId) {
    return counters.get(instanceKey, ExecutionCounterKind.ELEMENT, elementId).unresolved() > 0;
  }

  private static boolean isDefinitionTimer(final TimerInstance timer) {
    return timer.getElementInstanceKey() < 0;
  }
}
