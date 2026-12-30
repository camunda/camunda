/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.os;

import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.TENANT_INDEX_NAME;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN_CHILD;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.MEMBER_ID;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.MEMBER_TYPE;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.TENANT_ID;

import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.os.reader.OpensearchReaderUtil;
import io.camunda.optimize.service.db.os.writer.OpenSearchWriterUtil;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.util.configuration.condition.OpenSearchCondition;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.opensearch.client.opensearch._types.OpType;
import org.opensearch.client.opensearch._types.Refresh;
import org.opensearch.client.opensearch._types.Result;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.DeleteRequest;
import org.opensearch.client.opensearch.core.GetRequest;
import org.opensearch.client.opensearch.core.GetResponse;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.UpdateRequest;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@Conditional(OpenSearchCondition.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public class TenantRepositoryOS implements TenantRepository {

  private final OptimizeOpenSearchClient osClient;

  public TenantRepositoryOS(final OptimizeOpenSearchClient osClient) {
    this.osClient = osClient;
  }

  @Override
  public Optional<TenantDto> get(final String tenantId) {
    final GetResponse<Map> response =
        osClient.get(
            new GetRequest.Builder().index(TENANT_INDEX_NAME).id(TenantDto.documentId(tenantId)),
            Map.class,
            "Could not read tenant " + tenantId);
    return response.found()
        ? Optional.ofNullable(response.source()).map(TenantDto::fromDocument)
        : Optional.empty();
  }

  @Override
  public List<TenantDto> getAll() {
    return searchAll(term(JOIN, JOIN_PARENT)).stream().map(TenantDto::fromDocument).toList();
  }

  @Override
  public void upsert(final TenantDto tenant) {
    if (get(tenant.tenantId()).isEmpty()) {
      osClient.deleteByQuery(membersOf(tenant.tenantId()), true, true, TENANT_INDEX_NAME);
    }
    index(tenant, OpType.Index);
  }

  @Override
  public boolean update(final TenantDto tenant) {
    try {
      osClient.update(
          new UpdateRequest.Builder<Void, Map<String, Object>>()
              .index(TENANT_INDEX_NAME)
              .id(TenantDto.documentId(tenant.tenantId()))
              .doc(tenant.toDocument())
              .refresh(Refresh.True),
          "Could not update tenant " + tenant.tenantId());
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isNotFound(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean insertIfAbsent(final TenantDto tenant) {
    if (get(tenant.tenantId()).isPresent()) {
      return false;
    }
    osClient.deleteByQuery(membersOf(tenant.tenantId()), true, true, TENANT_INDEX_NAME);
    return createIfAbsent(tenant);
  }

  @Override
  public boolean createIfAbsent(final TenantDto tenant) {
    try {
      index(tenant, OpType.Create);
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  private void index(final TenantDto tenant, final OpType opType) {
    osClient.index(
        new IndexRequest.Builder<Map<String, Object>>()
            .index(TENANT_INDEX_NAME)
            .id(TenantDto.documentId(tenant.tenantId()))
            .opType(opType)
            .refresh(Refresh.True)
            .document(tenant.toDocument()));
  }

  @Override
  public void delete(final String tenantId) {
    osClient.deleteByQuery(membersOf(tenantId), true, true, TENANT_INDEX_NAME);
    osClient.delete(
        new DeleteRequest.Builder()
            .index(TENANT_INDEX_NAME)
            .id(TenantDto.documentId(tenantId))
            .refresh(Refresh.True),
        "Could not delete tenant " + tenantId);
  }

  @Override
  public SearchQueryResult<TenantDto> search(final SearchQueryPage page) {
    return OpensearchReaderUtil.searchPage(
        osClient,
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
    return OpensearchReaderUtil.searchPage(
        osClient,
        TENANT_INDEX_NAME,
        and(membersOf(tenantId), term(MEMBER_TYPE, memberType.name())),
        List.of(MEMBER_ID, MEMBER_TYPE),
        page,
        TenantMemberDto::fromDocument,
        "Could not read members of tenant " + tenantId);
  }

  @Override
  public List<TenantMemberDto> getMembers(final String tenantId) {
    return searchAll(membersOf(tenantId)).stream().map(TenantMemberDto::fromDocument).toList();
  }

  @Override
  public List<String> getMemberIds(final String tenantId, final EntityType memberType) {
    return searchAll(and(membersOf(tenantId), term(MEMBER_TYPE, memberType.name()))).stream()
        .map(document -> TenantMemberDto.fromDocument(document).memberId())
        .toList();
  }

  @Override
  public List<TenantMemberDto> getMembersIfExists(final String tenantId) {
    final var query =
        Query.of(q -> q.hasParent(h -> h.parentType(JOIN_PARENT).query(term(TENANT_ID, tenantId))));
    return searchAll(query).stream().map(TenantMemberDto::fromDocument).toList();
  }

  @Override
  public boolean addMember(final String tenantId, final TenantMemberDto member) {
    try {
      osClient.index(
          new IndexRequest.Builder<Map<String, Object>>()
              .index(TENANT_INDEX_NAME)
              .id(member.documentId(tenantId))
              // a join child must live on its parent's shard
              .routing(TenantDto.documentId(tenantId))
              .opType(OpType.Create)
              .refresh(Refresh.True)
              .document(member.toDocument(tenantId)));
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean removeMember(final String tenantId, final TenantMemberDto member) {
    return osClient
            .delete(
                new DeleteRequest.Builder()
                    .index(TENANT_INDEX_NAME)
                    .id(member.documentId(tenantId))
                    .routing(TenantDto.documentId(tenantId))
                    .refresh(Refresh.True),
                "Could not remove member " + member.memberId() + " from tenant " + tenantId)
            .result()
        == Result.Deleted;
  }

  @Override
  public List<TenantDto> getByIds(final Collection<String> tenantIds) {
    if (tenantIds.isEmpty()) {
      return List.of();
    }
    final Query query = and(term(JOIN, JOIN_PARENT), stringTerms(TENANT_ID, tenantIds));
    return searchAll(query).stream().map(TenantDto::fromDocument).toList();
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
    return searchAll(query).stream()
        .map(TenantDto::fromDocument)
        .map(TenantDto::tenantId)
        .collect(Collectors.toSet());
  }

  @Override
  public void removeMemberFromAllTenants(final EntityType memberType, final String memberId) {
    osClient.deleteByQuery(
        and(term(MEMBER_TYPE, memberType.name()), term(MEMBER_ID, memberId)),
        true,
        true,
        TENANT_INDEX_NAME);
  }

  private static Query membersOf(final String tenantId) {
    return Query.of(q -> q.parentId(p -> p.type(JOIN_CHILD).id(TenantDto.documentId(tenantId))));
  }

  private List<Map<String, Object>> searchAll(final Query query) {
    return (List<Map<String, Object>>)
        (List)
            osClient.scrollValues(
                new SearchRequest.Builder()
                    .index(TENANT_INDEX_NAME)
                    .query(query)
                    .size(LIST_FETCH_LIMIT),
                Map.class);
  }
}
