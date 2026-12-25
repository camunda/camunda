/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.element;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public record ExecutionLimit(@Nullable Integer maxActivations, @Nullable Integer retryActivations) {

  public static final ExecutionLimit UNSET = new ExecutionLimit(null, null);

  public ExecutionLimit orElse(final ExecutionLimit defaults) {
    if (maxActivations == null && retryActivations == null) {
      return defaults;
    }
    if (defaults == UNSET || (maxActivations != null && retryActivations != null)) {
      return this;
    }
    return new ExecutionLimit(
        maxActivations != null ? maxActivations : defaults.maxActivations,
        retryActivations != null ? retryActivations : defaults.retryActivations);
  }
}
