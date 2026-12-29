/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind;
import io.camunda.zeebe.engine.state.immutable.ExecutionCounterState;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public interface MutableExecutionCounterState extends ExecutionCounterState {
  void increment(long processInstanceKey, ExecutionCounterKind kind, DirectBuffer elementId);

  void markBreach(long processInstanceKey, ExecutionCounterKind kind, DirectBuffer elementId);

  void clearBreach(long processInstanceKey, ExecutionCounterKind kind, DirectBuffer elementId);

  void moveBreach(
      long processInstanceKey, ExecutionCounterKind kind, DirectBuffer source, DirectBuffer target);

  void removeAll(long processInstanceKey);
}
