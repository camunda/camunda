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

@NullMarked
public record VariableHistoryItemQueryResultConfig(boolean includeFullValue)
    implements QueryResultConfig {

  public static VariableHistoryItemQueryResultConfig of(
      final Function<Builder, ObjectBuilder<VariableHistoryItemQueryResultConfig>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder implements ObjectBuilder<VariableHistoryItemQueryResultConfig> {

    private boolean includeFullValue = false;

    public Builder includeFullValue(final boolean includeFullValue) {
      this.includeFullValue = includeFullValue;
      return this;
    }

    @Override
    public VariableHistoryItemQueryResultConfig build() {
      return new VariableHistoryItemQueryResultConfig(includeFullValue);
    }
  }
}
