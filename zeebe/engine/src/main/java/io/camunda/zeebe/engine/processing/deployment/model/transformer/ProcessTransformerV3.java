/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer;

import io.camunda.zeebe.engine.processing.deployment.model.transformation.ModelElementTransformer;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.TransformContext;
import io.camunda.zeebe.engine.processing.deployment.model.transformer.zeebe.ExecutionLimitDefinitionTransformer;
import io.camunda.zeebe.model.bpmn.instance.Process;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class ProcessTransformerV3 implements ModelElementTransformer<Process> {

  private final ProcessTransformerV2 delegate = new ProcessTransformerV2();

  @Override
  public Class<Process> getType() {
    return Process.class;
  }

  @Override
  public void transform(final Process element, final TransformContext context) {
    delegate.transform(element, context);
    context
        .getCurrentProcess()
        .setExecutionLimit(ExecutionLimitDefinitionTransformer.transform(element));
  }
}
