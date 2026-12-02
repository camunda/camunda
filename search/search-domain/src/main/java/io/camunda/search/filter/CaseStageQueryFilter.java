/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

package io.camunda.search.filter;

import static io.camunda.util.CollectionUtil.addValuesToList;
import static io.camunda.util.CollectionUtil.collectValues;

import io.camunda.util.FilterUtil;
import io.camunda.util.ObjectBuilder;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Filter of the search for the stages of cases, not to be confused with {@link CaseStageFilter}.
 */
@NullMarked
public record CaseStageQueryFilter(List<Operation<Long>> caseKeyOperations) implements FilterBase {

  public static final class Builder implements ObjectBuilder<CaseStageQueryFilter> {
    private @Nullable List<Operation<Long>> caseKeyOperations;

    public Builder caseKeyOperations(final List<Operation<Long>> operations) {
      caseKeyOperations = addValuesToList(caseKeyOperations, operations);
      return this;
    }

    public Builder caseKeys(final Long value, final Long... values) {
      return caseKeyOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder caseKeyOperations(
        final Operation<Long> operation, final Operation<Long>... operations) {
      return caseKeyOperations(collectValues(operation, operations));
    }

    @Override
    public CaseStageQueryFilter build() {
      return new CaseStageQueryFilter(
          Objects.requireNonNullElseGet(caseKeyOperations, Collections::emptyList));
    }
  }
}
