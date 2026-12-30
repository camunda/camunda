/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.es;

import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.TENANT_INDEX_NAME;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN_CHILD;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.MEMBER_ID;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.MEMBER_TYPE;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.TENANT_ID;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.es.builders.OptimizeDeleteRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeGetRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeIndexRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeSearchRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeUpdateRequestBuilderES;
import io.camunda.optimize.service.db.es.reader.ElasticsearchReaderUtil;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import io.camunda.security.api.model.authz.EntityType;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@Conditional(ElasticSearchCondition.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public class TenantRepositoryES implements TenantRepository {

  private final OptimizeElasticsearchClient esClient;
  private final TaskRepositoryES taskRepositoryES;
  private final ConfigurationService configurationService;
  private final ObjectMapper objectMapper;

  public TenantRepositoryES(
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
  public Optional<TenantDto> get(final String tenantId) {
    try {
      final GetResponse<Map> response =
          esClient.get(
              OptimizeGetRequestBuilderES.of(
                  g ->
                      g.optimizeIndex(esClient, TENANT_INDEX_NAME)
                          .id(TenantDto.documentId(tenantId))),
              Map.class);
      return response.found()
          ? Optional.ofNullable(response.source()).map(TenantDto::fromDocument)
          : Optional.empty();
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read tenant " + tenantId, e);
    }
  }

  @Override
  public List<TenantDto> getAll() {
    return searchAll(Query.of(q -> q.term(t -> t.field(JOIN).value(JOIN_PARENT))), "tenants")
        .stream()
        .map(TenantDto::fromDocument)
        .toList();
  }

  @Override
  public void upsert(final TenantDto tenant) {
    if (get(tenant.tenantId()).isEmpty()) {
      deleteOrphanedMembers(tenant.tenantId());
    }
    index(tenant, OpType.Index);
  }

  @Override
  public boolean update(final TenantDto tenant) {
    try {
      esClient.update(
          OptimizeUpdateRequestBuilderES.<Object, Map<String, Object>>of(
              u ->
                  u.optimizeIndex(esClient, TENANT_INDEX_NAME)
                      .id(TenantDto.documentId(tenant.tenantId()))
                      .doc(tenant.toDocument())
                      .refresh(Refresh.True)),
          Object.class);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.NOT_FOUND.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not update tenant " + tenant.tenantId(), e);
    }
  }

  @Override
  public boolean insertIfAbsent(final TenantDto tenant) {
    if (get(tenant.tenantId()).isPresent()) {
      return false;
    }
    deleteOrphanedMembers(tenant.tenantId());
    return createIfAbsent(tenant);
  }

  @Override
  public boolean createIfAbsent(final TenantDto tenant) {
    try {
      index(tenant, OpType.Create);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    }
  }

  private void deleteOrphanedMembers(final String tenantId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        membersOf(tenantId),
        "orphaned members of tenant " + tenantId,
        true,
        true,
        TENANT_INDEX_NAME);
  }

  private void index(final TenantDto tenant, final OpType opType) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, TENANT_INDEX_NAME)
                      .id(TenantDto.documentId(tenant.tenantId()))
                      .opType(opType)
                      .refresh(Refresh.True)
                      .document(tenant.toDocument())));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not persist tenant " + tenant.tenantId(), e);
    }
  }

  @Override
  public void delete(final String tenantId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        membersOf(tenantId), "members of tenant " + tenantId, true, true, TENANT_INDEX_NAME);
    try {
      esClient.delete(
          OptimizeDeleteRequestBuilderES.of(
              d ->
                  d.optimizeIndex(esClient, TENANT_INDEX_NAME)
                      .id(TenantDto.documentId(tenantId))
                      .refresh(Refresh.True)));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not delete tenant " + tenantId, e);
    }
  }

  @Override
  public SearchQueryResult<TenantDto> search(final SearchQueryPage page) {
    return ElasticsearchReaderUtil.searchPage(
        esClient,
        TENANT_INDEX_NAME,
        term(JOIN, JOIN_PARENT),
        List.of(TENANT_ID),
        page,
        TenantDto::fromDocument,
        "Could not read tenants");
  }

  @Override
  public SearchQueryResult<TenantMemberDto> searchMembers(
      final String tenantId, final EntityType memberType, final SearchQueryPage page) {
    return ElasticsearchReaderUtil.searchPage(
        esClient,
        TENANT_INDEX_NAME,
        and(membersOf(tenantId), term(MEMBER_TYPE, memberType.name())),
        List.of(MEMBER_ID, MEMBER_TYPE),
        page,
        TenantMemberDto::fromDocument,
        "Could not read members of tenant " + tenantId);
  }

  @Override
  public List<TenantMemberDto> getMembers(final String tenantId) {
    return searchAll(membersOf(tenantId), "members of tenant " + tenantId).stream()
        .map(TenantMemberDto::fromDocument)
        .toList();
  }

  @Override
  public List<String> getMemberIds(final String tenantId, final EntityType memberType) {
    return searchAll(
            and(membersOf(tenantId), term(MEMBER_TYPE, memberType.name())),
            "members of tenant " + tenantId)
        .stream()
        .map(document -> TenantMemberDto.fromDocument(document).memberId())
        .toList();
  }

  @Override
  public List<TenantMemberDto> getMembersIfExists(final String tenantId) {
    final var query =
        Query.of(q -> q.hasParent(h -> h.parentType(JOIN_PARENT).query(term(TENANT_ID, tenantId))));
    return searchAll(query, "members of tenant " + tenantId).stream()
        .map(TenantMemberDto::fromDocument)
        .toList();
  }

  @Override
  public boolean addMember(final String tenantId, final TenantMemberDto member) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, TENANT_INDEX_NAME)
                      .id(member.documentId(tenantId))
                      .routing(TenantDto.documentId(tenantId))
                      .opType(OpType.Create)
                      .refresh(Refresh.True)
                      .document(member.toDocument(tenantId))));
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not add member " + member.memberId() + " to tenant " + tenantId, e);
    }
  }

  @Override
  public boolean removeMember(final String tenantId, final TenantMemberDto member) {
    try {
      return esClient
              .delete(
                  OptimizeDeleteRequestBuilderES.of(
                      d ->
                          d.optimizeIndex(esClient, TENANT_INDEX_NAME)
                              .id(member.documentId(tenantId))
                              .routing(TenantDto.documentId(tenantId))
                              .refresh(Refresh.True)))
              .result()
          == Result.Deleted;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not remove member " + member.memberId() + " from tenant " + tenantId, e);
    }
  }

  @Override
  public List<TenantDto> getByIds(final Collection<String> tenantIds) {
    if (tenantIds.isEmpty()) {
      return List.of();
    }
    final Query query = and(term(JOIN, JOIN_PARENT), stringTerms(TENANT_ID, tenantIds));
    return searchAll(query, "tenants by id").stream().map(TenantDto::fromDocument).toList();
  }

  @Override
  public Set<String> getTenantIdsOfMembers(
      final EntityType memberType, final Collection<String> memberIds) {
    if (memberIds.isEmpty()) {
      return Set.of();
    }
    final Query membersQuery =
        and(term(MEMBER_TYPE, memberType.name()), stringTerms(MEMBER_ID, memberIds));
    final var query = Query.of(q -> q.hasChild(h -> h.type(JOIN_CHILD).query(membersQuery)));
    return searchAll(query, "tenants of " + memberType + " members").stream()
        .map(TenantDto::fromDocument)
        .map(TenantDto::tenantId)
        .collect(Collectors.toSet());
  }

  @Override
  public void removeMemberFromAllTenants(final EntityType memberType, final String memberId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        and(term(MEMBER_TYPE, memberType.name()), term(MEMBER_ID, memberId)),
        "memberships of " + memberType + " " + memberId,
        true,
        true,
        TENANT_INDEX_NAME);
  }

  private static Query membersOf(final String tenantId) {
    return Query.of(q -> q.parentId(p -> p.type(JOIN_CHILD).id(TenantDto.documentId(tenantId))));
  }

  private List<Map<String, Object>> searchAll(final Query query, final String description) {
    final int scrollTimeout =
        configurationService.getElasticSearchConfiguration().getScrollTimeoutInSeconds();
    final SearchResponse<Map> response;
    try {
      response =
          esClient.search(
              OptimizeSearchRequestBuilderES.of(
                  s ->
                      s.optimizeIndex(esClient, TENANT_INDEX_NAME)
                          .query(query)
                          .size(LIST_FETCH_LIMIT)
                          .scroll(Time.of(t -> t.time(scrollTimeout + "s")))),
              Map.class);
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read " + description, e);
    }
    return (List<Map<String, Object>>)
        (List)
            ElasticsearchReaderUtil.retrieveAllScrollResults(
                response, Map.class, objectMapper, esClient, scrollTimeout);
  }
}
