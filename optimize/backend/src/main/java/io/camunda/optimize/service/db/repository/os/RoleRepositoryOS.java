/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.os;

import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.ROLE_INDEX_NAME;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.JOIN_CHILD;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.MEMBER_ID;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.MEMBER_TYPE;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.ROLE_ID;

import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.os.reader.OpensearchReaderUtil;
import io.camunda.optimize.service.db.os.writer.OpenSearchWriterUtil;
import io.camunda.optimize.service.db.repository.RoleRepository;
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
public class RoleRepositoryOS implements RoleRepository {

  private final OptimizeOpenSearchClient osClient;

  public RoleRepositoryOS(final OptimizeOpenSearchClient osClient) {
    this.osClient = osClient;
  }

  @Override
  public Optional<RoleDto> get(final String roleId) {
    final GetResponse<Map> response =
        osClient.get(
            new GetRequest.Builder().index(ROLE_INDEX_NAME).id(RoleDto.documentId(roleId)),
            Map.class,
            "Could not read role " + roleId);
    return response.found()
        ? Optional.ofNullable(response.source()).map(RoleDto::fromDocument)
        : Optional.empty();
  }

  @Override
  public List<RoleDto> getAll() {
    return searchAll(term(JOIN, JOIN_PARENT)).stream().map(RoleDto::fromDocument).toList();
  }

  @Override
  public void upsert(final RoleDto role) {
    if (get(role.roleId()).isEmpty()) {
      // an addMember racing a delete of this id can leave members behind; a new role must not
      // inherit them
      osClient.deleteByQuery(membersOf(role.roleId()), true, true, ROLE_INDEX_NAME);
    }
    index(role, OpType.Index);
  }

  @Override
  public boolean update(final RoleDto role) {
    try {
      osClient.update(
          new UpdateRequest.Builder<Void, Map<String, Object>>()
              .index(ROLE_INDEX_NAME)
              .id(RoleDto.documentId(role.roleId()))
              .doc(role.toDocument())
              .refresh(Refresh.True),
          "Could not update role " + role.roleId());
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isNotFound(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean insertIfAbsent(final RoleDto role) {
    if (get(role.roleId()).isPresent()) {
      return false;
    }
    osClient.deleteByQuery(membersOf(role.roleId()), true, true, ROLE_INDEX_NAME);
    return createIfAbsent(role);
  }

  @Override
  public boolean createIfAbsent(final RoleDto role) {
    try {
      index(role, OpType.Create);
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  private void index(final RoleDto role, final OpType opType) {
    osClient.index(
        new IndexRequest.Builder<Map<String, Object>>()
            .index(ROLE_INDEX_NAME)
            .id(RoleDto.documentId(role.roleId()))
            .opType(opType)
            .refresh(Refresh.True)
            .document(role.toDocument()));
  }

  @Override
  public void delete(final String roleId) {
    osClient.deleteByQuery(membersOf(roleId), true, true, ROLE_INDEX_NAME);
    osClient.delete(
        new DeleteRequest.Builder()
            .index(ROLE_INDEX_NAME)
            .id(RoleDto.documentId(roleId))
            .refresh(Refresh.True),
        "Could not delete role " + roleId);
  }

  @Override
  public SearchQueryResult<RoleDto> search(final SearchQueryPage page) {
    return searchPage(term(JOIN, JOIN_PARENT), page);
  }

  @Override
  public SearchQueryResult<RoleDto> search(
      final SearchQueryPage page, final Collection<String> roleIds) {
    if (roleIds.isEmpty()) {
      return new SearchQueryResult<>(List.of(), 0);
    }
    return searchPage(and(term(JOIN, JOIN_PARENT), stringTerms(ROLE_ID, roleIds)), page);
  }

  private SearchQueryResult<RoleDto> searchPage(final Query query, final SearchQueryPage page) {
    return OpensearchReaderUtil.searchPage(
        osClient,
        ROLE_INDEX_NAME,
        query,
        List.of(ROLE_ID),
        page,
        RoleDto::fromDocument,
        "Could not read roles");
  }

  @Override
  public SearchQueryResult<RoleMemberDto> searchMembers(
      final String roleId, final EntityType memberType, final SearchQueryPage page) {
    return OpensearchReaderUtil.searchPage(
        osClient,
        ROLE_INDEX_NAME,
        and(membersOf(roleId), term(MEMBER_TYPE, memberType.name())),
        List.of(MEMBER_ID, MEMBER_TYPE),
        page,
        RoleMemberDto::fromDocument,
        "Could not read members of role " + roleId);
  }

  @Override
  public List<RoleMemberDto> getMembers(final String roleId) {
    return searchAll(membersOf(roleId)).stream().map(RoleMemberDto::fromDocument).toList();
  }

  @Override
  public List<String> getMemberIds(final String roleId, final EntityType memberType) {
    return searchAll(and(membersOf(roleId), term(MEMBER_TYPE, memberType.name()))).stream()
        .map(document -> RoleMemberDto.fromDocument(document).memberId())
        .toList();
  }

  @Override
  public List<RoleMemberDto> getMembersIfExists(final String roleId) {
    final var query =
        Query.of(q -> q.hasParent(h -> h.parentType(JOIN_PARENT).query(term(ROLE_ID, roleId))));
    return searchAll(query).stream().map(RoleMemberDto::fromDocument).toList();
  }

  @Override
  public boolean addMember(final String roleId, final RoleMemberDto member) {
    try {
      osClient.index(
          new IndexRequest.Builder<Map<String, Object>>()
              .index(ROLE_INDEX_NAME)
              .id(member.documentId(roleId))
              // a join child must live on its parent's shard
              .routing(RoleDto.documentId(roleId))
              .opType(OpType.Create)
              .refresh(Refresh.True)
              .document(member.toDocument(roleId)));
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean removeMember(final String roleId, final RoleMemberDto member) {
    return osClient
            .delete(
                new DeleteRequest.Builder()
                    .index(ROLE_INDEX_NAME)
                    .id(member.documentId(roleId))
                    .routing(RoleDto.documentId(roleId))
                    .refresh(Refresh.True),
                "Could not remove member " + member.memberId() + " from role " + roleId)
            .result()
        == Result.Deleted;
  }

  @Override
  public void removeMemberFromAllRoles(final EntityType memberType, final String memberId) {
    osClient.deleteByQuery(
        and(term(MEMBER_TYPE, memberType.name()), term(MEMBER_ID, memberId)),
        true,
        true,
        ROLE_INDEX_NAME);
  }

  @Override
  public Set<String> getRoleIdsOfMembers(
      final EntityType memberType, final Collection<String> memberIds) {
    if (memberIds.isEmpty()) {
      return Set.of();
    }
    final Query membersQuery =
        and(term(MEMBER_TYPE, memberType.name()), stringTerms(MEMBER_ID, memberIds));
    final var query = Query.of(q -> q.hasChild(h -> h.type(JOIN_CHILD).query(membersQuery)));
    return searchAll(query).stream()
        .map(RoleDto::fromDocument)
        .map(RoleDto::roleId)
        .collect(Collectors.toSet());
  }

  private static Query membersOf(final String roleId) {
    return Query.of(q -> q.parentId(p -> p.type(JOIN_CHILD).id(RoleDto.documentId(roleId))));
  }

  private List<Map<String, Object>> searchAll(final Query query) {
    return (List<Map<String, Object>>)
        (List)
            osClient.scrollValues(
                new SearchRequest.Builder()
                    .index(ROLE_INDEX_NAME)
                    .query(query)
                    .size(LIST_FETCH_LIMIT),
                Map.class);
  }
}
