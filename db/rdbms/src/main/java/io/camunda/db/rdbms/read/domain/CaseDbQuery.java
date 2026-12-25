/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.read.domain;

import io.camunda.search.entities.CaseEntity;
import io.camunda.search.filter.CaseFilter;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.util.ObjectBuilder;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

public record CaseDbQuery(
    CaseFilter filter,
    List<String> authorizedResourceIds,
    List<String> authorizedTenantIds,
    DbQuerySorting<CaseEntity> sort,
    DbQueryPage page) {

  public static CaseDbQuery of(final Function<CaseDbQuery.Builder, ObjectBuilder<CaseDbQuery>> fn) {
    return fn.apply(new CaseDbQuery.Builder()).build();
  }

  public static final class Builder implements ObjectBuilder<CaseDbQuery> {

    private static final CaseFilter EMPTY_FILTER = FilterBuilders.caseFilter().build();

    private CaseFilter filter;
    private List<String> authorizedResourceIds = Collections.emptyList();
    private List<String> authorizedTenantIds = Collections.emptyList();
    private DbQuerySorting<CaseEntity> sort;
    private DbQueryPage page;

    public Builder filter(final CaseFilter value) {
      filter = value;
      return this;
    }

    public Builder authorizedResourceIds(final List<String> authorizedResourceIds) {
      this.authorizedResourceIds = authorizedResourceIds;
      return this;
    }

    public Builder authorizedTenantIds(final List<String> authorizedTenantIds) {
      this.authorizedTenantIds = authorizedTenantIds;
      return this;
    }

    public Builder sort(final DbQuerySorting<CaseEntity> value) {
      sort = value;
      return this;
    }

    public Builder page(final DbQueryPage value) {
      page = value;
      return this;
    }

    public Builder filter(final Function<CaseFilter.Builder, ObjectBuilder<CaseFilter>> fn) {
      return filter(FilterBuilders.caseFilter(fn));
    }

    public Builder sort(
        final Function<
                DbQuerySorting.Builder<CaseEntity>, ObjectBuilder<DbQuerySorting<CaseEntity>>>
            fn) {
      return sort(DbQuerySorting.of(fn));
    }

    @Override
    public CaseDbQuery build() {
      filter = Objects.requireNonNullElse(filter, EMPTY_FILTER);
      sort = Objects.requireNonNullElse(sort, new DbQuerySorting<>(List.of()));
      authorizedResourceIds = Objects.requireNonNullElse(authorizedResourceIds, List.of());
      authorizedTenantIds = Objects.requireNonNullElse(authorizedTenantIds, List.of());
      return new CaseDbQuery(filter, authorizedResourceIds, authorizedTenantIds, sort, page);
    }
  }
}
