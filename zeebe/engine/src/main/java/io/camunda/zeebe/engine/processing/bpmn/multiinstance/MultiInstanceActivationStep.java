/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import io.camunda.zeebe.engine.state.instance.ElementInstance;

final class MultiInstanceActivationStep {
  private MultiInstanceActivationStep() {}

  static int remaining(final ElementInstance body, final int inputSize) {
    return inputSize - body.getMultiInstanceLoopCounter() - body.getReservedChildren();
  }

  static boolean canActivate(final ElementInstance body, final int inputSize, final int window) {
    // Wait for a written child command to be processed before scheduling another.
    return canContinueActivating(body)
        && body.getReservedChildren() == 0
        && body.getNumberOfActiveElementInstances() < window
        && remaining(body, inputSize) > 0;
  }

  static boolean canContinueActivating(final ElementInstance body) {
    return isRunning(body)
        && !body.isCompletionConditionFulfilled()
        && body.getBlockedChildren() == 0;
  }

  static boolean canComplete(final ElementInstance body, final int inputSize) {
    return isRunning(body)
        && body.getNumberOfActiveElementInstances() == 0
        && body.getActiveSequenceFlows() == 0
        && (body.isCompletionConditionFulfilled()
            || (remaining(body, inputSize) == 0 && body.getReservedChildren() == 0));
  }

  private static boolean isRunning(final ElementInstance body) {
    return body.isActive() && !body.isInterrupted();
  }
}
