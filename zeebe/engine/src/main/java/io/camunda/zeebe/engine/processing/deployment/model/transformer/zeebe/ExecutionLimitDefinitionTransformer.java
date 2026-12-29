/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer.zeebe;

import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutionLimit;
import io.camunda.zeebe.model.bpmn.instance.BaseElement;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public final class ExecutionLimitDefinitionTransformer {

  private ExecutionLimitDefinitionTransformer() {}

  public static ExecutionLimit transform(final BaseElement element) {
    final var definition = element.getSingleExtensionElement(ZeebeExecutionLimitDefinition.class);
    if (definition == null) {
      return ExecutionLimit.UNSET;
    }
    return new ExecutionLimit(
        parseLimit(definition.getMaxActivations()), parseLimit(definition.getRetryActivations()));
  }

  private static @Nullable Integer parseLimit(final @Nullable String value) {
    return value == null ? null : Integer.valueOf(value);
  }
}
