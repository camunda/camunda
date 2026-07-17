/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;

/**
 * Single source of truth deciding whether an element activation participates in loop detection.
 *
 * <p>The activation check (performed by {@code BpmnStreamProcessor}) and the activation counter
 * increment (performed by {@code ProcessInstanceElementActivatingV4Applier}) both delegate to
 * {@link #shouldCount} for the base decision. This guarantees the dangerous direction never
 * happens: an element that is checked is always counted, so the threshold is never evaluated
 * against a counter that was never incremented.
 *
 * <p>A multi-instance body and its children share an element ID. Exclude both because the regular
 * activation counter cannot distinguish loop iterations from collection items.
 */
public final class LoopDetectionFilter {

  private LoopDetectionFilter() {}

  /**
   * @param value the record of the activated element
   * @param flowScopeInstance the flow scope, or {@code null} for the root
   * @return {@code true} if this activation should be counted for loop detection
   */
  public static boolean shouldCount(
      final ProcessInstanceRecord value, final ElementInstance flowScopeInstance) {
    return value.getBpmnElementType() != BpmnElementType.MULTI_INSTANCE_BODY
        && (flowScopeInstance == null
            || flowScopeInstance.getValue().getBpmnElementType()
                != BpmnElementType.MULTI_INSTANCE_BODY);
  }
}
