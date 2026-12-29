/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer;

import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.ModelElementTransformer;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.TransformContext;
import io.camunda.zeebe.engine.processing.deployment.model.transformer.zeebe.ExecutionLimitDefinitionTransformer;
import io.camunda.zeebe.model.bpmn.instance.FlowNode;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class FlowNodeTransformerV2 implements ModelElementTransformer<FlowNode> {

  private final FlowNodeTransformer delegate = new FlowNodeTransformer();

  @Override
  public Class<FlowNode> getType() {
    return FlowNode.class;
  }

  @Override
  public void transform(final FlowNode flowNode, final TransformContext context) {
    delegate.transform(flowNode, context);
    final var process = context.getCurrentProcess();
    final var element = process.getElementById(flowNode.getId(), ExecutableFlowNode.class);
    element.setExecutionLimit(
        ExecutionLimitDefinitionTransformer.transform(flowNode)
            .orElse(process.getExecutionLimit()));
  }
}
