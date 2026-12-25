/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

package io.camunda.search.query;

import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.filter.UserTaskFilter;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.search.sort.UserTaskSort;
import io.camunda.util.ObjectBuilder;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * @param includeVariables names of the variables to return, with their effective value, on each
 *     user task of the page. Never filters the tasks. Not part of the store query: the service
 *     reads them after the page has been found. Empty when no variables are requested.
 */
public final record UserTaskQuery(
    UserTaskFilter filter, UserTaskSort sort, SearchQueryPage page, List<String> includeVariables)
    implements TypedSearchQuery<UserTaskFilter, UserTaskSort> {

  public UserTaskQuery {
    includeVariables = List.copyOf(includeVariables);
  }

  public UserTaskQuery(
      final UserTaskFilter filter, final UserTaskSort sort, final SearchQueryPage page) {
    this(filter, sort, page, List.of());
  }

  public static UserTaskQuery of(final Function<Builder, ObjectBuilder<UserTaskQuery>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder extends SearchQueryBase.AbstractQueryBuilder<Builder>
      implements TypedSearchQueryBuilder<UserTaskQuery, Builder, UserTaskFilter, UserTaskSort> {

    private static final UserTaskFilter EMPTY_FILTER = FilterBuilders.userTask().build();
    private static final UserTaskSort EMPTY_SORT = SortOptionBuilders.userTask().build();

    private UserTaskFilter filter;
    private UserTaskSort sort;
    private List<String> includeVariables = List.of();

    @Override
    public Builder filter(final UserTaskFilter value) {
      filter = value;
      return this;
    }

    @Override
    public Builder sort(final UserTaskSort value) {
      sort = value;
      return this;
    }

    public Builder filter(
        final Function<UserTaskFilter.Builder, ObjectBuilder<UserTaskFilter>> fn) {
      return filter(FilterBuilders.userTask(fn));
    }

    public Builder sort(final Function<UserTaskSort.Builder, ObjectBuilder<UserTaskSort>> fn) {
      return sort(SortOptionBuilders.userTask(fn));
    }

    public Builder includeVariables(final List<String> value) {
      includeVariables = Objects.requireNonNullElse(value, List.of());
      return this;
    }

    @Override
    protected Builder self() {
      return this;
    }

    @Override
    public UserTaskQuery build() {
      filter = Objects.requireNonNullElse(filter, EMPTY_FILTER);
      sort = Objects.requireNonNullElse(sort, EMPTY_SORT);
      return new UserTaskQuery(filter, sort, page(), includeVariables);
    }
  }
}
