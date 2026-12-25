/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.filter;

import static io.camunda.search.clients.query.SearchQueryBuilders.and;
import static io.camunda.search.clients.query.SearchQueryBuilders.hasParentQuery;
import static io.camunda.search.clients.query.SearchQueryBuilders.longOperations;
import static io.camunda.search.clients.query.SearchQueryBuilders.stringTerms;
import static io.camunda.search.clients.query.SearchQueryBuilders.term;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.CASE_JOIN_RELATION;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.CASE_KEY;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.JOIN;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.PROCESS_DEFINITION_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.STAGE_JOIN_RELATION;

import io.camunda.search.clients.query.SearchQuery;
import io.camunda.search.filter.CaseStageQueryFilter;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import java.util.ArrayList;

public class CaseStageQueryFilterTransformer extends IndexFilterTransformer<CaseStageQueryFilter> {

  public CaseStageQueryFilterTransformer(final IndexDescriptor indexDescriptor) {
    super(indexDescriptor);
  }

  @Override
  public SearchQuery toSearchQuery(final CaseStageQueryFilter filter) {
    // the index also holds the cases, which are never a stage
    final var queries = new ArrayList<SearchQuery>();
    queries.add(term(JOIN, STAGE_JOIN_RELATION));
    queries.addAll(longOperations(CASE_KEY, filter.caseKeyOperations()));
    return and(queries);
  }

  // a stage carries no authorization data of its own, it is as visible as its case
  @Override
  protected SearchQuery toAuthorizationCheckSearchQuery(
      final RequiredAuthorization<?> authorization) {
    return hasParentQuery(
        CASE_JOIN_RELATION, stringTerms(PROCESS_DEFINITION_ID, authorization.resourceIds()));
  }
}
