/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import jakarta.validation.Valid;

/**
 * The body of an authorization search, shaped as in the Orchestration Cluster API: {@code
 * {"filter": {...}, "page": {"from": 0, "limit": 100}}}. A missing filter does not filter, a
 * missing page falls back to the default page.
 */
public record AuthorizationSearchQueryRequest(
    @Valid AuthorizationFilter filter, @Valid SearchQueryPage page) {

  public AuthorizationSearchQueryRequest {
    filter = filter == null ? new AuthorizationFilter() : filter;
    page = page == null ? new SearchQueryPage(null, null) : page;
  }

  public AuthorizationSearchQueryRequest() {
    this(null, null);
  }
}
