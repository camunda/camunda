/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

package io.camunda.search.query;

import io.camunda.search.filter.CaseStageQueryFilter;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.sort.CaseStageSort;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.util.ObjectBuilder;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public final record CaseStageQuery(
    CaseStageQueryFilter filter, CaseStageSort sort, SearchQueryPage page)
    implements TypedSearchQuery<CaseStageQueryFilter, CaseStageSort> {

  public static CaseStageQuery of(final Function<Builder, ObjectBuilder<CaseStageQuery>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder extends AbstractQueryBuilder<Builder>
      implements TypedSearchQueryBuilder<
          CaseStageQuery, Builder, CaseStageQueryFilter, CaseStageSort> {

    private static final CaseStageQueryFilter EMPTY_FILTER =
        FilterBuilders.caseStageQuery().build();
    private static final CaseStageSort EMPTY_SORT = SortOptionBuilders.caseStage().build();

    private @Nullable CaseStageQueryFilter filter;
    private @Nullable CaseStageSort sort;

    @Override
    public Builder filter(final CaseStageQueryFilter value) {
      filter = value;
      return this;
    }

    @Override
    public Builder sort(final CaseStageSort value) {
      sort = value;
      return this;
    }

    public Builder filter(
        final Function<CaseStageQueryFilter.Builder, ObjectBuilder<CaseStageQueryFilter>> fn) {
      return filter(FilterBuilders.caseStageQuery(fn));
    }

    public Builder sort(final Function<CaseStageSort.Builder, ObjectBuilder<CaseStageSort>> fn) {
      return sort(SortOptionBuilders.caseStage(fn));
    }

    @Override
    protected Builder self() {
      return this;
    }

    @Override
    public CaseStageQuery build() {
      filter = Objects.requireNonNullElse(filter, EMPTY_FILTER);
      sort = Objects.requireNonNullElse(sort, EMPTY_SORT);
      return new CaseStageQuery(filter, sort, page());
    }
  }
}
