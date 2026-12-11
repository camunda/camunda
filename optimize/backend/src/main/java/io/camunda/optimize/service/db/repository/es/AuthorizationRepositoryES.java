/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.es;

import static io.camunda.optimize.service.db.DatabaseConstants.AUTHORIZATION_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.ID;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.OWNER_ID;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.OWNER_TYPE;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.PERMISSION_TYPES;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.RESOURCE_ID;
import static io.camunda.optimize.service.db.schema.index.AuthorizationIndex.RESOURCE_TYPE;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.rest.Page;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.es.builders.OptimizeDeleteRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeGetRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeIndexRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeSearchRequestBuilderES;
import io.camunda.optimize.service.db.es.reader.ElasticsearchReaderUtil;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public class AuthorizationRepositoryES implements AuthorizationRepository {

  private final OptimizeElasticsearchClient esClient;
  private final TaskRepositoryES taskRepositoryES;
  private final ConfigurationService configurationService;
  private final ObjectMapper objectMapper;

  public AuthorizationRepositoryES(
      final OptimizeElasticsearchClient esClient,
      final TaskRepositoryES taskRepositoryES,
      final ConfigurationService configurationService,
      final ObjectMapper objectMapper) {
    this.esClient = esClient;
    this.taskRepositoryES = taskRepositoryES;
    this.configurationService = configurationService;
    this.objectMapper = objectMapper;
  }

  @Override
  public Optional<AuthorizationDto> get(final String id) {
    try {
      final GetResponse<Map> response =
          esClient.get(
              OptimizeGetRequestBuilderES.of(
                  g -> g.optimizeIndex(esClient, AUTHORIZATION_INDEX_NAME).id(id)),
              Map.class);
      return response.found()
          ? Optional.ofNullable(response.source()).map(AuthorizationDto::fromDocument)
          : Optional.empty();
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read authorization " + id, e);
    }
  }

  @Override
  public Page<AuthorizationDto> search(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final Collection<String> resourceIds,
      final int offset,
      final int limit) {
    final List<Query> filters = new ArrayList<>();
    if (ownerType != null) {
      filters.add(term(OWNER_TYPE, ownerType.name()));
    }
    if (ownerId != null) {
      filters.add(term(OWNER_ID, ownerId));
    }
    if (!resourceIds.isEmpty()) {
      filters.add(stringTerms(RESOURCE_ID, resourceIds));
    }
    final SearchResponse<Map> response =
        search(
            and(filters.toArray(Query[]::new)),
            s ->
                s.sort(o -> o.field(f -> f.field(ID).order(SortOrder.Asc)))
                    .from(offset)
                    .size(limit));
    final List<AuthorizationDto> items =
        response.hits().hits().stream()
            .map(Hit::source)
            .filter(Objects::nonNull)
            .map(AuthorizationRepositoryES::toAuthorization)
            .toList();
    final var total = response.hits().total();
    return new Page<>(
        offset,
        limit,
        total == null ? items.size() : total.value(),
        ID,
        io.camunda.optimize.dto.optimize.query.sorting.SortOrder.ASC,
        items);
  }

  @Override
  public List<AuthorizationDto> getByOwners(
      final AuthorizationResourceType resourceType,
      final Map<AuthorizationOwnerType, Set<String>> owners) {
    return searchByOwners(resourceType, owners, List.of());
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
        List.of(
            stringTerms(RESOURCE_ID, resourceIds), term(PERMISSION_TYPES, permissionType.name())));
  }

  private List<AuthorizationDto> searchByOwners(
      final AuthorizationResourceType resourceType,
      final Map<AuthorizationOwnerType, Set<String>> owners,
      final List<Query> filters) {
    final List<Query> ownerQueries =
        owners.entrySet().stream()
            .filter(owner -> !owner.getValue().isEmpty())
            .map(owner -> ownedBy(owner.getKey(), owner.getValue()))
            .toList();
    if (ownerQueries.isEmpty()) {
      return List.of();
    }
    return searchAll(
        Query.of(
            q ->
                q.bool(
                    b ->
                        b.filter(
                                f -> f.term(t -> t.field(RESOURCE_TYPE).value(resourceType.name())))
                            .filter(filters)
                            .should(ownerQueries)
                            .minimumShouldMatch("1"))));
  }

  @Override
  public List<AuthorizationDto> getByResourceIds(
      final AuthorizationResourceType resourceType,
      final Collection<String> resourceIds,
      final PermissionType permissionType) {
    if (resourceIds.isEmpty()) {
      return List.of();
    }
    return searchAll(
        and(
            term(RESOURCE_TYPE, resourceType.name()),
            stringTerms(RESOURCE_ID, resourceIds),
            term(PERMISSION_TYPES, permissionType.name())));
  }

  private static Query ownedBy(final AuthorizationOwnerType ownerType, final Set<String> ownerIds) {
    final List<FieldValue> ids = ownerIds.stream().map(FieldValue::of).toList();
    return Query.of(
        q ->
            q.bool(
                b ->
                    b.filter(f -> f.term(t -> t.field(OWNER_TYPE).value(ownerType.name())))
                        .filter(f -> f.terms(t -> t.field(OWNER_ID).terms(v -> v.value(ids))))));
  }

  private List<AuthorizationDto> searchAll(final Query query) {
    final int scrollTimeout =
        configurationService.getElasticSearchConfiguration().getScrollTimeoutInSeconds();
    final SearchResponse<Map> response =
        search(
            query, s -> s.size(LIST_FETCH_LIMIT).scroll(Time.of(t -> t.time(scrollTimeout + "s"))));
    return ElasticsearchReaderUtil.retrieveAllScrollResults(
            response, Map.class, objectMapper, esClient, scrollTimeout)
        .stream()
        .map(AuthorizationRepositoryES::toAuthorization)
        .toList();
  }

  private SearchResponse<Map> search(
      final Query query, final UnaryOperator<SearchRequest.Builder> paging) {
    try {
      return esClient.search(
          OptimizeSearchRequestBuilderES.of(
              s -> paging.apply(s.optimizeIndex(esClient, AUTHORIZATION_INDEX_NAME).query(query))),
          Map.class);
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read authorizations", e);
    }
  }

  private static AuthorizationDto toAuthorization(final Object document) {
    return AuthorizationDto.fromDocument((Map<String, Object>) document);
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
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    }
  }

  private void index(final AuthorizationDto authorization, final OpType opType) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, AUTHORIZATION_INDEX_NAME)
                      .id(authorization.id())
                      .opType(opType)
                      .refresh(Refresh.True)
                      .document(authorization.toDocument())));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not persist authorization " + authorization.id(), e);
    }
  }

  @Override
  public void delete(final String id) {
    try {
      esClient.delete(
          OptimizeDeleteRequestBuilderES.of(
              d ->
                  d.optimizeIndex(esClient, AUTHORIZATION_INDEX_NAME)
                      .id(id)
                      .refresh(Refresh.True)));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not delete authorization " + id, e);
    }
  }

  @Override
  public void deleteByOwner(final AuthorizationOwnerType ownerType, final String ownerId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        and(term(OWNER_TYPE, ownerType.name()), term(OWNER_ID, ownerId)),
        "authorizations of " + ownerType + " " + ownerId,
        true,
        true,
        AUTHORIZATION_INDEX_NAME);
  }
}
