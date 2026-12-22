/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import static io.camunda.optimize.service.db.DatabaseConstants.MAX_RESPONSE_SIZE_LIMIT;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

public record SearchQueryRequest<F>(F filter, @Valid SearchQueryPage page) {

  public SearchQueryRequest {
    page = page == null ? new SearchQueryPage(null, null) : page;
  }

  /** The requested page, or the default page when the request has no body. */
  public static SearchQueryPage pageOf(final SearchQueryRequest<?> query) {
    return query == null ? new SearchQueryPage(null, null) : query.page();
  }

  public record SearchQueryPage(
      @Min(0) Integer from, @Min(0) @Max(MAX_RESPONSE_SIZE_LIMIT) Integer limit) {

    public static final int DEFAULT_FROM = 0;
    public static final int DEFAULT_LIMIT = 100;

    public SearchQueryPage {
      from = from == null ? DEFAULT_FROM : from;
      limit = limit == null ? DEFAULT_LIMIT : limit;
    }

    /** The database refuses to read past {@code MAX_RESPONSE_SIZE_LIMIT} results. */
    @AssertTrue(message = "from + limit must not exceed " + MAX_RESPONSE_SIZE_LIMIT + " results")
    public boolean isWithinResultWindow() {
      return (long) from + limit <= MAX_RESPONSE_SIZE_LIMIT;
    }
  }
}
