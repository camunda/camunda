/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static io.camunda.service.authorization.Authorizations.COMMENT_READ_AUTHORIZATION;

import io.camunda.search.clients.CommentSearchClient;
import io.camunda.search.entities.CommentEntity;
import io.camunda.search.query.CommentQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.service.search.core.SearchQueryService;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerCreateCommentRequest;
import io.camunda.zeebe.protocol.impl.record.value.comment.CommentRecord;
import java.util.concurrent.CompletableFuture;

/** Comments on process instances, for example the notes of case workers on a case. */
public final class CommentServices
    extends SearchQueryService<CommentServices, CommentQuery, CommentEntity> {

  private final CommentSearchClient commentSearchClient;

  public CommentServices(
      final String physicalTenantId,
      final BrokerClient brokerClient,
      final SecurityContextProvider securityContextProvider,
      final CommentSearchClient commentSearchClient,
      final ApiServicesExecutorProvider executorProvider,
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter) {
    super(
        physicalTenantId,
        brokerClient,
        securityContextProvider,
        executorProvider,
        brokerRequestAuthorizationConverter);
    this.commentSearchClient = commentSearchClient;
  }

  public CompletableFuture<CreatedComment> createComment(
      final CommentCreateRequest request, final CamundaAuthentication authentication) {
    return sendBrokerRequestWithFullResponse(
            new BrokerCreateCommentRequest()
                .setProcessInstanceKey(request.processInstanceKey())
                .setContent(request.content()),
            authentication)
        .thenApply(response -> new CreatedComment(response.getKey(), response.getResponse()));
  }

  @Override
  public SearchQueryResult<CommentEntity> search(
      final CommentQuery query, final CamundaAuthentication authentication) {
    return executeSearchRequest(
        () ->
            commentSearchClient
                .withSecurityContext(
                    securityContextProvider.provideSecurityContext(
                        authentication, COMMENT_READ_AUTHORIZATION))
                .searchComments(query));
  }

  /** Searches the comments of one process instance, on top of the filter of the query. */
  public SearchQueryResult<CommentEntity> searchByProcessInstance(
      final long processInstanceKey,
      final CommentQuery query,
      final CamundaAuthentication authentication) {
    return search(
        CommentQuery.of(
            b ->
                b.filter(query.filter().toBuilder().processInstanceKeys(processInstanceKey).build())
                    .sort(query.sort())
                    .page(query.page())),
        authentication);
  }

  public record CommentCreateRequest(long processInstanceKey, String content) {}

  /** The comment the engine added; its key is the key of the event, not part of the record. */
  public record CreatedComment(long commentKey, CommentRecord comment) {}
}
