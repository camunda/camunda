/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.os;

import static io.camunda.optimize.service.db.DatabaseConstants.AUTHORIZATION_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.matchAll;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.or;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.OWNER_ID;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.OWNER_TYPE;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.PERMISSION_TYPES;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.RESOURCE_ID;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.RESOURCE_TYPE;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.util.configuration.condition.OpenSearchCondition;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.opensearch.client.opensearch._types.OpType;
import org.opensearch.client.opensearch._types.Refresh;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.DeleteRequest;
import org.opensearch.client.opensearch.core.GetRequest;
import org.opensearch.client.opensearch.core.GetResponse;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.transport.httpclient5.ResponseException;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@Conditional(OpenSearchCondition.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public class AuthorizationRepositoryOS implements AuthorizationRepository {

  private final OptimizeOpenSearchClient osClient;

  public AuthorizationRepositoryOS(final OptimizeOpenSearchClient osClient) {
    this.osClient = osClient;
  }

  @Override
  public Optional<AuthorizationDto> get(final String id) {
    final GetResponse<Map> response =
        osClient.get(
            new GetRequest.Builder().index(AUTHORIZATION_INDEX_NAME).id(id),
            Map.class,
            "Could not read authorization " + id);
    return response.found()
        ? Optional.ofNullable(response.source()).map(AuthorizationDto::fromDocument)
        : Optional.empty();
  }

  @Override
  public List<AuthorizationDto> getAll() {
    return search(matchAll());
  }

  @Override
  public List<AuthorizationDto> getByOwners(
      final AuthorizationResourceType resourceType,
      final Map<AuthorizationOwnerType, Set<String>> owners) {
    return searchByOwners(resourceType, owners, matchAll());
  }

  @Override
  public List<AuthorizationDto> getByOwnersAndResourceIds(
      final AuthorizationResourceType resourceType,
      final Map<AuthorizationOwnerType, Set<String>> owners,
      final Collection<String> resourceIds,
      final PermissionType permissionType) {
    if (resourceIds.isEmpty()) {
      return List.of();
    }
    return searchByOwners(
        resourceType,
        owners,
        and(stringTerms(RESOURCE_ID, resourceIds), term(PERMISSION_TYPES, permissionType.name())));
  }

  private List<AuthorizationDto> searchByOwners(
      final AuthorizationResourceType resourceType,
      final Map<AuthorizationOwnerType, Set<String>> owners,
      final Query filter) {
    final List<Query> ownerQueries =
        owners.entrySet().stream()
            .filter(owner -> !owner.getValue().isEmpty())
            .map(
                owner ->
                    and(
                        term(OWNER_TYPE, owner.getKey().name()),
                        stringTerms(OWNER_ID, owner.getValue())))
            .toList();
    if (ownerQueries.isEmpty()) {
      return List.of();
    }
    return search(and(term(RESOURCE_TYPE, resourceType.name()), filter, or(ownerQueries)));
  }

  @Override
  public List<AuthorizationDto> getByResourceIds(
      final AuthorizationResourceType resourceType,
      final Collection<String> resourceIds,
      final PermissionType permissionType) {
    if (resourceIds.isEmpty()) {
      return List.of();
    }
    return search(
        and(
            term(RESOURCE_TYPE, resourceType.name()),
            stringTerms(RESOURCE_ID, resourceIds),
            term(PERMISSION_TYPES, permissionType.name())));
  }

  private List<AuthorizationDto> search(final Query query) {
    return osClient
        .scrollValues(
            new SearchRequest.Builder()
                .index(AUTHORIZATION_INDEX_NAME)
                .query(query)
                .size(LIST_FETCH_LIMIT),
            Map.class)
        .stream()
        .map(document -> AuthorizationDto.fromDocument((Map<String, Object>) document))
        .toList();
  }

  @Override
  public void upsert(final AuthorizationDto authorization) {
    index(authorization, OpType.Index);
  }

  @Override
  public boolean insertIfAbsent(final AuthorizationDto authorization) {
    try {
      index(authorization, OpType.Create);
      return true;
    } catch (final RuntimeException e) {
      if (isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  /**
   * The OpenSearch transport reports the 409 of an existing id as a {@link ResponseException},
   * which the client wraps, so look for it along the cause chain.
   */
  private static boolean isConflict(final Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof final ResponseException response
          && response.status() == HttpStatus.CONFLICT.value()) {
        return true;
      }
    }
    return false;
  }

  private void index(final AuthorizationDto authorization, final OpType opType) {
    osClient.index(
        new IndexRequest.Builder<Map<String, Object>>()
            .index(AUTHORIZATION_INDEX_NAME)
            .id(authorization.id())
            .opType(opType)
            .refresh(Refresh.True)
            .document(authorization.toDocument()));
  }

  @Override
  public void delete(final String id) {
    osClient.delete(
        new DeleteRequest.Builder().index(AUTHORIZATION_INDEX_NAME).id(id).refresh(Refresh.True),
        "Could not delete authorization " + id);
  }
}
