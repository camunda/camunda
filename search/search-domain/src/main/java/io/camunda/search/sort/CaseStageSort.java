/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

package io.camunda.search.sort;

import io.camunda.util.ObjectBuilder;
import java.util.List;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final record CaseStageSort(List<FieldSorting> orderings) implements SortOption {

  @Override
  public List<FieldSorting> getFieldSortings() {
    return orderings;
  }

  public static CaseStageSort of(final Function<Builder, ObjectBuilder<CaseStageSort>> fn) {
    return SortOptionBuilders.caseStage(fn);
  }

  public static final class Builder extends AbstractBuilder<Builder>
      implements ObjectBuilder<CaseStageSort> {

    public Builder elementId() {
      currentOrdering = new FieldSorting("elementId", null);
      return this;
    }

    @Override
    protected Builder self() {
      return this;
    }

    @Override
    public CaseStageSort build() {
      return new CaseStageSort(orderings);
    }
  }
}
