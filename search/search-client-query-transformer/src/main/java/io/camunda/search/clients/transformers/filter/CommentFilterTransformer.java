/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.filter;

import static io.camunda.search.clients.query.SearchQueryBuilders.and;
import static io.camunda.search.clients.query.SearchQueryBuilders.dateTimeOperations;
import static io.camunda.search.clients.query.SearchQueryBuilders.longOperations;
import static io.camunda.search.clients.query.SearchQueryBuilders.stringOperations;
import static io.camunda.search.clients.query.SearchQueryBuilders.stringTerms;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.BPMN_PROCESS_ID;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.CREATION_DATE;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.CREATOR_ID;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.KEY;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.PROCESS_INSTANCE_KEY;

import io.camunda.search.clients.query.SearchQuery;
import io.camunda.search.filter.CommentFilter;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.webapps.schema.descriptors.IndexDescriptor;
import java.util.ArrayList;

public class CommentFilterTransformer extends IndexFilterTransformer<CommentFilter> {

  public CommentFilterTransformer(final IndexDescriptor indexDescriptor) {
    super(indexDescriptor);
  }

  @Override
  public SearchQuery toSearchQuery(final CommentFilter filter) {
    final var queries = new ArrayList<SearchQuery>();
    queries.addAll(longOperations(KEY, filter.commentKeyOperations()));
    queries.addAll(longOperations(PROCESS_INSTANCE_KEY, filter.processInstanceKeyOperations()));
    queries.addAll(stringOperations(CREATOR_ID, filter.creatorIdOperations()));
    queries.addAll(dateTimeOperations(CREATION_DATE, filter.creationDateOperations()));
    return and(queries);
  }

  @Override
  protected SearchQuery toAuthorizationCheckSearchQuery(
      final RequiredAuthorization<?> authorization) {
    return stringTerms(BPMN_PROCESS_ID, authorization.resourceIds());
  }
}
