/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

package io.camunda.search.query;

import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.filter.VariableFilter;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.result.QueryResultConfigBuilders;
import io.camunda.search.result.VariableQueryResultConfig;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.search.sort.VariableSort;
import io.camunda.util.ObjectBuilder;
import java.util.Objects;
import java.util.function.Function;

public final record VariableQuery(
    VariableFilter filter,
    VariableSort sort,
    SearchQueryPage page,
    VariableQueryResultConfig resultConfig)
    implements TypedSearchQuery<VariableFilter, VariableSort> {

  public VariableQuery(
      final VariableFilter filter, final VariableSort sort, final SearchQueryPage page) {
    this(filter, sort, page, QueryResultConfigBuilders.variable().build());
  }

  public static VariableQuery of(final Function<Builder, ObjectBuilder<VariableQuery>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder extends SearchQueryBase.AbstractQueryBuilder<Builder>
      implements TypedSearchQueryBuilder<VariableQuery, Builder, VariableFilter, VariableSort> {

    private static final VariableFilter EMPTY_FILTER = FilterBuilders.variable().build();
    private static final VariableSort EMPTY_SORT = SortOptionBuilders.variable().build();

    private VariableFilter filter;
    private VariableSort sort;
    private VariableQueryResultConfig resultConfig;

    @Override
    public Builder filter(final VariableFilter value) {
      filter = value;
      return this;
    }

    @Override
    public Builder sort(final VariableSort value) {
      sort = value;
      return this;
    }

    public Builder filter(
        final Function<VariableFilter.Builder, ObjectBuilder<VariableFilter>> fn) {
      return filter(FilterBuilders.variable(fn));
    }

    public Builder sort(final Function<VariableSort.Builder, ObjectBuilder<VariableSort>> fn) {
      return sort(SortOptionBuilders.variable(fn));
    }

    public Builder resultConfig(final VariableQueryResultConfig value) {
      resultConfig = value;
      return this;
    }

    public Builder resultConfig(
        final Function<VariableQueryResultConfig.Builder, ObjectBuilder<VariableQueryResultConfig>>
            fn) {
      return resultConfig(QueryResultConfigBuilders.variable(fn));
    }

    @Override
    protected Builder self() {
      return this;
    }

    @Override
    public VariableQuery build() {
      filter = Objects.requireNonNullElse(filter, EMPTY_FILTER);
      sort = Objects.requireNonNullElse(sort, EMPTY_SORT);
      resultConfig =
          Objects.requireNonNullElse(resultConfig, QueryResultConfigBuilders.variable().build());
      return new VariableQuery(filter, sort, page(), resultConfig);
    }
  }
}
