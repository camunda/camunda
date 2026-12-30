/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.es;

import static io.camunda.optimize.service.db.DatabaseConstants.GROUP_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.GROUP_ID;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN_CHILD;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.MEMBER_ID;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.MEMBER_TYPE;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.GetResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.es.builders.OptimizeDeleteRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeGetRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeIndexRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeSearchRequestBuilderES;
import io.camunda.optimize.service.db.es.builders.OptimizeUpdateRequestBuilderES;
import io.camunda.optimize.service.db.es.reader.ElasticsearchReaderUtil;
import io.camunda.optimize.service.db.repository.GroupRepository;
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
public class GroupRepositoryES implements GroupRepository {

  private final OptimizeElasticsearchClient esClient;
  private final TaskRepositoryES taskRepositoryES;
  private final ConfigurationService configurationService;
  private final ObjectMapper objectMapper;

  public GroupRepositoryES(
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
  public Optional<GroupDto> get(final String groupId) {
    try {
      final GetResponse<Map> response =
          esClient.get(
              OptimizeGetRequestBuilderES.of(
                  g ->
                      g.optimizeIndex(esClient, GROUP_INDEX_NAME).id(GroupDto.documentId(groupId))),
              Map.class);
      return response.found()
          ? Optional.ofNullable(response.source()).map(GroupDto::fromDocument)
          : Optional.empty();
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not read group " + groupId, e);
    }
  }

  @Override
  public SearchQueryResult<GroupDto> search(final SearchQueryPage page) {
    return ElasticsearchReaderUtil.searchPage(
        esClient,
        GROUP_INDEX_NAME,
        term(JOIN, JOIN_PARENT),
        List.of(GROUP_ID),
        page,
        GroupDto::fromDocument,
        "Could not read groups");
  }

  @Override
  public List<GroupDto> getAll() {
    return searchAll(Query.of(q -> q.term(t -> t.field(JOIN).value(JOIN_PARENT))), "groups")
        .stream()
        .map(GroupDto::fromDocument)
        .toList();
  }

  @Override
  public void upsert(final GroupDto group) {
    if (get(group.groupId()).isEmpty()) {
      deleteOrphanedMembers(group.groupId());
    }
    index(group, OpType.Index);
  }

  @Override
  public boolean update(final GroupDto group) {
    try {
      esClient.update(
          OptimizeUpdateRequestBuilderES.<Object, Map<String, Object>>of(
              u ->
                  u.optimizeIndex(esClient, GROUP_INDEX_NAME)
                      .id(GroupDto.documentId(group.groupId()))
                      .doc(group.toDocument())
                      .refresh(Refresh.True)),
          Object.class);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.NOT_FOUND.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not update group " + group.groupId(), e);
    }
  }

  @Override
  public boolean insertIfAbsent(final GroupDto group) {
    if (get(group.groupId()).isPresent()) {
      return false;
    }
    deleteOrphanedMembers(group.groupId());
    return createIfAbsent(group);
  }

  @Override
  public boolean createIfAbsent(final GroupDto group) {
    try {
      index(group, OpType.Create);
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    }
  }

  /**
   * An addMember racing a delete of this id can leave members behind; a new group must not inherit
   * them, so abort rather than skip an orphan written during the cleanup.
   */
  private void deleteOrphanedMembers(final String groupId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        membersOf(groupId), "orphaned members of group " + groupId, true, true, GROUP_INDEX_NAME);
  }

  private void index(final GroupDto group, final OpType opType) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, GROUP_INDEX_NAME)
                      .id(GroupDto.documentId(group.groupId()))
                      .opType(opType)
                      .refresh(Refresh.True)
                      .document(group.toDocument())));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not persist group " + group.groupId(), e);
    }
  }

  @Override
  public void delete(final String groupId) {
    // abort on a concurrent member write, so the group is never deleted with a member left behind
    taskRepositoryES.tryDeleteByQueryRequest(
        membersOf(groupId), "members of group " + groupId, true, true, GROUP_INDEX_NAME);
    try {
      esClient.delete(
          OptimizeDeleteRequestBuilderES.of(
              d ->
                  d.optimizeIndex(esClient, GROUP_INDEX_NAME)
                      .id(GroupDto.documentId(groupId))
                      .refresh(Refresh.True)));
    } catch (final IOException e) {
      throw new OptimizeRuntimeException("Could not delete group " + groupId, e);
    }
  }

  @Override
  public SearchQueryResult<GroupMemberDto> searchMembers(
      final String groupId, final EntityType memberType, final SearchQueryPage page) {
    return ElasticsearchReaderUtil.searchPage(
        esClient,
        GROUP_INDEX_NAME,
        and(membersOf(groupId), term(MEMBER_TYPE, memberType.name())),
        List.of(MEMBER_ID, MEMBER_TYPE),
        page,
        GroupMemberDto::fromDocument,
        "Could not read members of group " + groupId);
  }

  @Override
  public List<GroupMemberDto> getMembers(final String groupId) {
    return searchAll(membersOf(groupId), "members of group " + groupId).stream()
        .map(GroupMemberDto::fromDocument)
        .toList();
  }

  @Override
  public List<String> getMemberIds(final String groupId, final EntityType memberType) {
    return searchAll(
            and(membersOf(groupId), term(MEMBER_TYPE, memberType.name())),
            "members of group " + groupId)
        .stream()
        .map(document -> GroupMemberDto.fromDocument(document).memberId())
        .toList();
  }

  @Override
  public List<GroupMemberDto> getMembersIfExists(final String groupId) {
    final var query =
        Query.of(q -> q.hasParent(h -> h.parentType(JOIN_PARENT).query(term(GROUP_ID, groupId))));
    return searchAll(query, "members of group " + groupId).stream()
        .map(GroupMemberDto::fromDocument)
        .toList();
  }

  @Override
  public boolean addMember(final String groupId, final GroupMemberDto member) {
    try {
      esClient.index(
          OptimizeIndexRequestBuilderES.of(
              b ->
                  b.optimizeIndex(esClient, GROUP_INDEX_NAME)
                      .id(member.documentId(groupId))
                      .routing(GroupDto.documentId(groupId))
                      .opType(OpType.Create)
                      .refresh(Refresh.True)
                      .document(member.toDocument(groupId))));
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == HttpStatus.CONFLICT.value()) {
        return false;
      }
      throw e;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not add member " + member.memberId() + " to group " + groupId, e);
    }
  }

  @Override
  public boolean removeMember(final String groupId, final GroupMemberDto member) {
    try {
      return esClient
              .delete(
                  OptimizeDeleteRequestBuilderES.of(
                      d ->
                          d.optimizeIndex(esClient, GROUP_INDEX_NAME)
                              .id(member.documentId(groupId))
                              .routing(GroupDto.documentId(groupId))
                              .refresh(Refresh.True)))
              .result()
          == Result.Deleted;
    } catch (final IOException e) {
      throw new OptimizeRuntimeException(
          "Could not remove member " + member.memberId() + " from group " + groupId, e);
    }
  }

  @Override
  public void removeMemberFromAllGroups(final EntityType memberType, final String memberId) {
    taskRepositoryES.tryDeleteByQueryRequest(
        and(term(MEMBER_TYPE, memberType.name()), term(MEMBER_ID, memberId)),
        "memberships of " + memberType + " " + memberId,
        true,
        true,
        GROUP_INDEX_NAME);
  }

  @Override
  public Set<String> getGroupIdsOfMembers(
      final EntityType memberType, final Collection<String> memberIds) {
    if (memberIds.isEmpty()) {
      return Set.of();
    }
    final Query membersQuery =
        and(term(MEMBER_TYPE, memberType.name()), stringTerms(MEMBER_ID, memberIds));
    final var query = Query.of(q -> q.hasChild(h -> h.type(JOIN_CHILD).query(membersQuery)));
    return searchAll(query, "groups of " + memberType + " members").stream()
        .map(GroupDto::fromDocument)
        .map(GroupDto::groupId)
        .collect(Collectors.toSet());
  }

  private static Query membersOf(final String groupId) {
    return Query.of(q -> q.parentId(p -> p.type(JOIN_CHILD).id(GroupDto.documentId(groupId))));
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
                      s.optimizeIndex(esClient, GROUP_INDEX_NAME)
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
