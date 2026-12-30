/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.es;

import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.ROLE_INDEX_NAME;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.JOIN_CHILD;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.MEMBER_ID;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.MEMBER_TYPE;
import static io.camunda.optimize.service.db.schema.index.RoleIndex.ROLE_ID;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.es.builders.OptimizeDeleteRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeGetRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeIndexRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeSearchRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeUpdateRequestBuilderES;
import io.camunda.optimize.service.db.es.reader.ElasticsearchReaderUtil;
import io.camunda.optimize.service.db.repository.RoleRepository;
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
public class RoleRepositoryES implements RoleRepository {

  private final OptimizeElasticsearchClient esClient;
  private final TaskRepositoryES taskRepositoryES;
  private final ConfigurationService configurationService;
  private final ObjectMapper objectMapper;

  public RoleRepositoryES(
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
  public Optional<RoleDto> get(final String roleId) {
    try {
      final GetResponse<Map> response =
          esClient.get(
              OptimizeGetRequestBuilderES.of(
                  g -> g.optimizeIndex(esClient, ROLE_INDEX_NAME).id(RoleDto.documentId(roleId))),
              Map.class);
      return response.found()
          ? Optional.ofNullable(response.source()).map(RoleDto::fromDocument)
          : Optional.empty();
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read role " + roleId, e);
    }
  }

  @Override
  public List<RoleDto> getAll() {
    return searchAll(Query.of(q -> q.term(t -> t.field(JOIN).value(JOIN_PARENT))), "roles").stream()
        .map(RoleDto::fromDocument)
        .toList();
  }

  @Override
  public void upsert(final RoleDto role) {
    if (get(role.roleId()).isEmpty()) {
      deleteOrphanedMembers(role.roleId());
    }
    index(role, OpType.Index);
  }

  @Override
  public boolean update(final RoleDto role) {
    try {
      esClient.update(
          OptimizeUpdateRequestBuilderES.<Object, Map<String, Object>>of(
              u ->
                  u.optimizeIndex(esClient, ROLE_INDEX_NAME)
                      .id(RoleDto.documentId(role.roleId()))
                      .doc(role.toDocument())
                      .refresh(Refresh.True)),
          Object.class);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.NOT_FOUND.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not update role " + role.roleId(), e);
    }
  }

  @Override
  public boolean insertIfAbsent(final RoleDto role) {
    if (get(role.roleId()).isPresent()) {
      return false;
    }
    deleteOrphanedMembers(role.roleId());
    return createIfAbsent(role);
  }

  @Override
  public boolean createIfAbsent(final RoleDto role) {
    try {
      index(role, OpType.Create);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    }
  }

  /**
   * An addMember racing a delete of this id can leave members behind; a new role must not inherit
   * them, so abort rather than skip an orphan written during the cleanup.
   */
  private void deleteOrphanedMembers(final String roleId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        membersOf(roleId), "orphaned members of role " + roleId, true, true, ROLE_INDEX_NAME);
  }

  private void index(final RoleDto role, final OpType opType) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, ROLE_INDEX_NAME)
                      .id(RoleDto.documentId(role.roleId()))
                      .opType(opType)
                      .refresh(Refresh.True)
                      .document(role.toDocument())));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not persist role " + role.roleId(), e);
    }
  }

  @Override
  public void delete(final String roleId) {
    // abort on a concurrent member write, so the role is never deleted with a member left behind
    taskRepositoryES.tryDeleteByQueryRequest(
        membersOf(roleId), "members of role " + roleId, true, true, ROLE_INDEX_NAME);
    try {
      esClient.delete(
          OptimizeDeleteRequestBuilderES.of(
              d ->
                  d.optimizeIndex(esClient, ROLE_INDEX_NAME)
                      .id(RoleDto.documentId(roleId))
                      .refresh(Refresh.True)));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not delete role " + roleId, e);
    }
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
    return ElasticsearchReaderUtil.searchPage(
        esClient,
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
    return ElasticsearchReaderUtil.searchPage(
        esClient,
        ROLE_INDEX_NAME,
        and(membersOf(roleId), term(MEMBER_TYPE, memberType.name())),
        List.of(MEMBER_ID, MEMBER_TYPE),
        page,
        RoleMemberDto::fromDocument,
        "Could not read members of role " + roleId);
  }

  @Override
  public List<RoleMemberDto> getMembers(final String roleId) {
    return searchAll(membersOf(roleId), "members of role " + roleId).stream()
        .map(RoleMemberDto::fromDocument)
        .toList();
  }

  @Override
  public List<String> getMemberIds(final String roleId, final EntityType memberType) {
    return searchAll(
            and(membersOf(roleId), term(MEMBER_TYPE, memberType.name())),
            "members of role " + roleId)
        .stream()
        .map(document -> RoleMemberDto.fromDocument(document).memberId())
        .toList();
  }

  @Override
  public List<RoleMemberDto> getMembersIfExists(final String roleId) {
    final var query =
        Query.of(q -> q.hasParent(h -> h.parentType(JOIN_PARENT).query(term(ROLE_ID, roleId))));
    return searchAll(query, "members of role " + roleId).stream()
        .map(RoleMemberDto::fromDocument)
        .toList();
  }

  @Override
  public boolean addMember(final String roleId, final RoleMemberDto member) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, ROLE_INDEX_NAME)
                      .id(member.documentId(roleId))
                      // a join child must live on its parent's shard
                      .routing(RoleDto.documentId(roleId))
                      .opType(OpType.Create)
                      .refresh(Refresh.True)
                      .document(member.toDocument(roleId))));
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not add member " + member.memberId() + " to role " + roleId, e);
    }
  }

  @Override
  public boolean removeMember(final String roleId, final RoleMemberDto member) {
    try {
      return esClient
              .delete(
                  OptimizeDeleteRequestBuilderES.of(
                      d ->
                          d.optimizeIndex(esClient, ROLE_INDEX_NAME)
                              .id(member.documentId(roleId))
                              .routing(RoleDto.documentId(roleId))
                              .refresh(Refresh.True)))
              .result()
          == Result.Deleted;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not remove member " + member.memberId() + " from role " + roleId, e);
    }
  }

  @Override
  public void removeMemberFromAllRoles(final EntityType memberType, final String memberId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        and(term(MEMBER_TYPE, memberType.name()), term(MEMBER_ID, memberId)),
        "memberships of " + memberType + " " + memberId,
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
    return searchAll(query, "roles of " + memberType + " members").stream()
        .map(RoleDto::fromDocument)
        .map(RoleDto::roleId)
        .collect(Collectors.toSet());
  }

  private static Query membersOf(final String roleId) {
    return Query.of(q -> q.parentId(p -> p.type(JOIN_CHILD).id(RoleDto.documentId(roleId))));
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
                      s.optimizeIndex(esClient, ROLE_INDEX_NAME)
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
