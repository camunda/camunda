/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.executionlimit;

import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public enum ExecutionCounterKind {
  ELEMENT((byte) 1),
  MULTI_INSTANCE_BODY((byte) 2);

  private final byte code;

  ExecutionCounterKind(final byte code) {
    this.code = code;
  }

  byte code() {
    return code;
  }

  public static @Nullable ExecutionCounterKind of(final BpmnElementType elementType) {
    return switch (elementType) {
      case MULTI_INSTANCE_BODY -> MULTI_INSTANCE_BODY;
      case UNSPECIFIED, PROCESS, SEQUENCE_FLOW, AD_HOC_SUB_PROCESS_INNER_INSTANCE -> null;
      default -> ELEMENT;
    };
  }
}
