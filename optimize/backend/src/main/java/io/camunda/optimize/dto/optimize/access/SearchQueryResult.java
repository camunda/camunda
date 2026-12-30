/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import java.util.List;
import java.util.function.Function;

/**
 * The response of an admin search, shaped as in the Orchestration Cluster API: {@code {"items":
 * [...], "page": {"totalItems": 42, "hasMoreTotalItems": false, "startCursor": null, "endCursor":
 * null}}}. The total is always exact and only offset pagination is supported, so there is never
 * more than the total and never a cursor.
 */
public record SearchQueryResult<T>(List<T> items, SearchQueryResultPage page) {

  public SearchQueryResult(final List<T> items, final long totalItems) {
    this(items, new SearchQueryResultPage(totalItems, false, null, null));
  }

  public <R> SearchQueryResult<R> map(final Function<T, R> mapper) {
    return new SearchQueryResult<>(items.stream().map(mapper).toList(), page);
  }

  public record SearchQueryResultPage(
      long totalItems, boolean hasMoreTotalItems, String startCursor, String endCursor) {}
}
