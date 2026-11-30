/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.query;

import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.filter.VariableHistoryItemFilter;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.result.QueryResultConfigBuilders;
import io.camunda.search.result.VariableHistoryItemQueryResultConfig;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.search.sort.VariableHistoryItemSort;
import io.camunda.util.ObjectBuilder;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public final record VariableHistoryItemQuery(
    VariableHistoryItemFilter filter,
    VariableHistoryItemSort sort,
    SearchQueryPage page,
    VariableHistoryItemQueryResultConfig resultConfig)
    implements TypedSearchQuery<VariableHistoryItemFilter, VariableHistoryItemSort> {

  public static VariableHistoryItemQuery of(
      final Function<Builder, ObjectBuilder<VariableHistoryItemQuery>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder extends SearchQueryBase.AbstractQueryBuilder<Builder>
      implements TypedSearchQueryBuilder<
          VariableHistoryItemQuery, Builder, VariableHistoryItemFilter, VariableHistoryItemSort> {

    private static final VariableHistoryItemFilter EMPTY_FILTER =
        FilterBuilders.variableHistoryItem().build();
    private static final VariableHistoryItemSort EMPTY_SORT =
        SortOptionBuilders.variableHistoryItem().build();
    private static final VariableHistoryItemQueryResultConfig EMPTY_RESULT_CONFIG =
        QueryResultConfigBuilders.variableHistoryItem().build();

    private @Nullable VariableHistoryItemFilter filter;
    private @Nullable VariableHistoryItemSort sort;
    private @Nullable VariableHistoryItemQueryResultConfig resultConfig;

    @Override
    public Builder filter(final VariableHistoryItemFilter value) {
      filter = value;
      return this;
    }

    @Override
    public Builder sort(final VariableHistoryItemSort value) {
      sort = value;
      return this;
    }

    public Builder filter(
        final Function<VariableHistoryItemFilter.Builder, ObjectBuilder<VariableHistoryItemFilter>>
            fn) {
      return filter(FilterBuilders.variableHistoryItem(fn));
    }

    public Builder sort(
        final Function<VariableHistoryItemSort.Builder, ObjectBuilder<VariableHistoryItemSort>>
            fn) {
      return sort(SortOptionBuilders.variableHistoryItem(fn));
    }

    public Builder resultConfig(final VariableHistoryItemQueryResultConfig value) {
      resultConfig = value;
      return this;
    }

    public Builder resultConfig(
        final Function<
                VariableHistoryItemQueryResultConfig.Builder,
                ObjectBuilder<VariableHistoryItemQueryResultConfig>>
            fn) {
      return resultConfig(QueryResultConfigBuilders.variableHistoryItem(fn));
    }

    @Override
    protected Builder self() {
      return this;
    }

    @Override
    public VariableHistoryItemQuery build() {
      filter = Objects.requireNonNullElse(filter, EMPTY_FILTER);
      sort = Objects.requireNonNullElse(sort, EMPTY_SORT);
      resultConfig = Objects.requireNonNullElse(resultConfig, EMPTY_RESULT_CONFIG);
      return new VariableHistoryItemQuery(filter, sort, page(), resultConfig);
    }
  }
}
