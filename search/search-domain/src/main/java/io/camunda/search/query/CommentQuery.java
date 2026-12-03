/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.query;

import io.camunda.search.filter.CommentFilter;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.sort.CommentSort;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.util.ObjectBuilder;
import java.util.Objects;
import java.util.function.Function;

public record CommentQuery(CommentFilter filter, CommentSort sort, SearchQueryPage page)
    implements TypedSearchQuery<CommentFilter, CommentSort> {

  public static CommentQuery of(final Function<Builder, ObjectBuilder<CommentQuery>> fn) {
    return fn.apply(new Builder()).build();
  }

  public static final class Builder extends SearchQueryBase.AbstractQueryBuilder<Builder>
      implements TypedSearchQueryBuilder<CommentQuery, Builder, CommentFilter, CommentSort> {

    private static final CommentFilter EMPTY_FILTER = FilterBuilders.comment().build();
    private static final CommentSort EMPTY_SORT = SortOptionBuilders.comment().build();

    private CommentFilter filter;
    private CommentSort sort;

    @Override
    public Builder filter(final CommentFilter value) {
      filter = value;
      return this;
    }

    @Override
    public Builder sort(final CommentSort value) {
      sort = value;
      return this;
    }

    public Builder filter(final Function<CommentFilter.Builder, ObjectBuilder<CommentFilter>> fn) {
      return filter(FilterBuilders.comment(fn));
    }

    public Builder sort(final Function<CommentSort.Builder, ObjectBuilder<CommentSort>> fn) {
      return sort(SortOptionBuilders.comment(fn));
    }

    @Override
    protected Builder self() {
      return this;
    }

    @Override
    public CommentQuery build() {
      filter = Objects.requireNonNullElse(filter, EMPTY_FILTER);
      sort = Objects.requireNonNullElse(sort, EMPTY_SORT);
      return new CommentQuery(filter, sort, page());
    }
  }
}
