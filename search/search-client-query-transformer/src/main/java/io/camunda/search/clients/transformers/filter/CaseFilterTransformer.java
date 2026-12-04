/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.filter;

import static io.camunda.search.clients.query.SearchQueryBuilders.and;
import static io.camunda.search.clients.query.SearchQueryBuilders.hasChildQuery;
import static io.camunda.search.clients.query.SearchQueryBuilders.longOperations;
import static io.camunda.search.clients.query.SearchQueryBuilders.stringOperations;
import static io.camunda.search.clients.query.SearchQueryBuilders.stringTerms;
import static io.camunda.search.clients.query.SearchQueryBuilders.term;
import static io.camunda.webapps.schema.descriptors.ProcessInstanceDependant.PROCESS_INSTANCE_KEY;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.BUSINESS_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.CASE_JOIN_RELATION;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.CASE_KEY;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.ELEMENT_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.JOIN;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.PROCESS_DEFINITION_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.STAGE_JOIN_RELATION;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.STATE;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.TENANT_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.TITLE;

import io.camunda.search.clients.query.SearchQuery;
import io.camunda.search.filter.CaseFilter;
import io.camunda.search.filter.CaseStageFilter;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import java.util.ArrayList;
import java.util.List;

public class CaseFilterTransformer extends IndexFilterTransformer<CaseFilter> {

  public CaseFilterTransformer(final IndexDescriptor indexDescriptor) {
    super(indexDescriptor);
  }

  @Override
  public SearchQuery toSearchQuery(final CaseFilter filter) {
    // the index also holds the stages of the cases, which are never a case
    final var queries = new ArrayList<SearchQuery>();
    queries.add(term(JOIN, CASE_JOIN_RELATION));
    queries.addAll(longOperations(CASE_KEY, filter.caseKeyOperations()));
    queries.addAll(longOperations(PROCESS_INSTANCE_KEY, filter.processInstanceKeyOperations()));
    queries.addAll(stringOperations(PROCESS_DEFINITION_ID, filter.processDefinitionIdOperations()));
    queries.addAll(stringOperations(BUSINESS_ID, filter.businessIdOperations()));
    queries.addAll(stringOperations(TITLE, filter.titleOperations()));
    queries.addAll(stringOperations(STATE, filter.stateOperations()));
    queries.addAll(stringOperations(TENANT_ID, filter.tenantIdOperations()));
    queries.addAll(stageQueries(filter.stageFilters()));
    return and(queries);
  }

  @Override
  protected SearchQuery toAuthorizationCheckSearchQuery(
      final RequiredAuthorization<?> authorization) {
    return stringTerms(PROCESS_DEFINITION_ID, authorization.resourceIds());
  }

  // One has_child query per stage filter, with the element id and the state inside it, so that
  // both have to match on the same stage document. Separate stage filters are separate has_child
  // queries, so they may be matched by different stages.
  private static List<SearchQuery> stageQueries(final List<CaseStageFilter> stageFilters) {
    final var queries = new ArrayList<SearchQuery>();
    for (final var stageFilter : stageFilters) {
      final var inner = new ArrayList<SearchQuery>();
      inner.addAll(stringOperations(ELEMENT_ID, stageFilter.elementIdOperations()));
      inner.addAll(stringOperations(STATE, stageFilter.stateOperations()));
      if (!inner.isEmpty()) {
        queries.add(hasChildQuery(STAGE_JOIN_RELATION, and(inner)));
      }
    }
    return queries;
  }
}
