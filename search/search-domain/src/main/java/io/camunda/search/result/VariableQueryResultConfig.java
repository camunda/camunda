/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.result;

import io.camunda.util.ObjectBuilder;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;

/**
 * Shapes what a variable search reads from the store.
 *
 * @param includeFullValue whether the untruncated {@code fullValue} is read. Defaults to {@code
 *     true}; when {@code false} only the stored preview ({@code value}, {@code isPreview}) is read.
 */
@NullMarked
public record VariableQueryResultConfig(boolean includeFullValue) implements QueryResultConfig {

  public static VariableQueryResultConfig of(
      final Function<Builder, ObjectBuilder<VariableQueryResultConfig>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder implements ObjectBuilder<VariableQueryResultConfig> {

    private boolean includeFullValue = true;

    public Builder includeFullValue(final boolean includeFullValue) {
      this.includeFullValue = includeFullValue;
      return this;
    }

    @Override
    public VariableQueryResultConfig build() {
      return new VariableQueryResultConfig(includeFullValue);
    }
  }
}
