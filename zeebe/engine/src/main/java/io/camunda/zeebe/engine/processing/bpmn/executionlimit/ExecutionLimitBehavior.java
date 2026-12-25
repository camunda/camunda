/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static io.camunda.zeebe.engine.processing.bpmn.BpmnElementProcessor.SUCCESS;
import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.state.executionlimit.ActivationCount;
import io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind;
import io.camunda.zeebe.engine.state.immutable.ExecutionCounterState;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.util.Either;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class ExecutionLimitBehavior {

  private final EngineConfiguration configuration;
  private final ExecutionCounterState counters;

  public ExecutionLimitBehavior(
      final EngineConfiguration configuration, final ExecutionCounterState counters) {
    this.configuration = configuration;
    this.counters = counters;
  }

  public Either<Failure, Void> admit(
      final ExecutableFlowElement element, final BpmnElementContext context) {
    if (!(element instanceof final ExecutableFlowNode flowNode)) {
      return SUCCESS;
    }
    final var kind = ExecutionCounterKind.of(context.getBpmnElementType());
    if (kind == null) {
      return SUCCESS;
    }
    final var limits = ExecutionLimits.resolve(flowNode, configuration);
    if (!limits.isEnabled()) {
      return SUCCESS;
    }

    final var counts = counters.get(context.getProcessInstanceKey(), kind, context.getElementId());
    final var breach = ExecutionLimitPolicy.check(counts, limits);
    if (breach.isEmpty()) {
      return SUCCESS;
    }
    final var message =
        describe(breach.get(), bufferAsString(context.getElementId()), counts, limits);
    return Either.left(new Failure(message, ErrorType.EXECUTION_LIMIT_EXCEEDED));
  }

  private static String describe(
      final ExecutionLimitPolicy.Breach breach,
      final String elementId,
      final ActivationCount counts,
      final ExecutionLimits limits) {
    return switch (breach) {
      case LIMIT ->
          "Expected to activate element '%s' at most %d times in this process instance, but this is activation %d."
              .formatted(elementId, limits.maxActivations(), counts.count());
      case RETRY_LIMIT ->
          "Expected at most %d activations of element '%s' after resolving its execution limit incident, including the resumed activation, but this is activation %d of that allowance."
              .formatted(
                  limits.retryActivations(), elementId, counts.count() - counts.lastBreach() + 1);
      case BLOCKED ->
          "Expected to activate element '%s', but another activation of this element has an unresolved execution limit incident."
              .formatted(elementId);
    };
  }
}
