/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository.os;

import static io.camunda.optimize.service.db.DatabaseConstants.GROUP_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.LIST_FETCH_LIMIT;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.os.client.dsl.QueryDSL.term;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.GROUP_ID;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN_CHILD;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.MEMBER_ID;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.MEMBER_TYPE;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.os.reader.OpensearchReaderUtil;
import io.camunda.optimize.service.db.os.writer.OpenSearchWriterUtil;
import io.camunda.optimize.service.db.repository.GroupRepository;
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
public class GroupRepositoryOS implements GroupRepository {

  private final OptimizeOpenSearchClient osClient;

  public GroupRepositoryOS(final OptimizeOpenSearchClient osClient) {
    this.osClient = osClient;
  }

  @Override
  public Optional<GroupDto> get(final String groupId) {
    final GetResponse<Map> response =
        osClient.get(
            new GetRequest.Builder().index(GROUP_INDEX_NAME).id(GroupDto.documentId(groupId)),
            Map.class,
            "Could not read group " + groupId);
    return response.found()
        ? Optional.ofNullable(response.source()).map(GroupDto::fromDocument)
        : Optional.empty();
  }

  @Override
  public SearchQueryResult<GroupDto> search(final SearchQueryPage page) {
    return OpensearchReaderUtil.searchPage(
        osClient,
        GROUP_INDEX_NAME,
        term(JOIN, JOIN_PARENT),
        List.of(GROUP_ID),
        page,
        GroupDto::fromDocument,
        "Could not read groups");
  }

  @Override
  public List<GroupDto> getAll() {
    return searchAll(term(JOIN, JOIN_PARENT)).stream().map(GroupDto::fromDocument).toList();
  }

  @Override
  public void upsert(final GroupDto group) {
    if (get(group.groupId()).isEmpty()) {
      // an addMember racing a delete of this id can leave members behind; a new group must not
      // inherit them
      osClient.deleteByQuery(membersOf(group.groupId()), true, true, GROUP_INDEX_NAME);
    }
    index(group, OpType.Index);
  }

  @Override
  public boolean update(final GroupDto group) {
    try {
      osClient.update(
          new UpdateRequest.Builder<Void, Map<String, Object>>()
              .index(GROUP_INDEX_NAME)
              .id(GroupDto.documentId(group.groupId()))
              .doc(group.toDocument())
              .refresh(Refresh.True),
          "Could not update group " + group.groupId());
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isNotFound(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean insertIfAbsent(final GroupDto group) {
    if (get(group.groupId()).isPresent()) {
      return false;
    }
    osClient.deleteByQuery(membersOf(group.groupId()), true, true, GROUP_INDEX_NAME);
    return createIfAbsent(group);
  }

  @Override
  public boolean createIfAbsent(final GroupDto group) {
    try {
      index(group, OpType.Create);
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  private void index(final GroupDto group, final OpType opType) {
    osClient.index(
        new IndexRequest.Builder<Map<String, Object>>()
            .index(GROUP_INDEX_NAME)
            .id(GroupDto.documentId(group.groupId()))
            .opType(opType)
            .refresh(Refresh.True)
            .document(group.toDocument()));
  }

  @Override
  public void delete(final String groupId) {
    osClient.deleteByQuery(membersOf(groupId), true, true, GROUP_INDEX_NAME);
    osClient.delete(
        new DeleteRequest.Builder()
            .index(GROUP_INDEX_NAME)
            .id(GroupDto.documentId(groupId))
            .refresh(Refresh.True),
        "Could not delete group " + groupId);
  }

  @Override
  public SearchQueryResult<GroupMemberDto> searchMembers(
      final String groupId, final EntityType memberType, final SearchQueryPage page) {
    return OpensearchReaderUtil.searchPage(
        osClient,
        GROUP_INDEX_NAME,
        and(membersOf(groupId), term(MEMBER_TYPE, memberType.name())),
        List.of(MEMBER_ID, MEMBER_TYPE),
        page,
        GroupMemberDto::fromDocument,
        "Could not read members of group " + groupId);
  }

  @Override
  public List<GroupMemberDto> getMembers(final String groupId) {
    return searchAll(membersOf(groupId)).stream().map(GroupMemberDto::fromDocument).toList();
  }

  @Override
  public List<String> getMemberIds(final String groupId, final EntityType memberType) {
    return searchAll(and(membersOf(groupId), term(MEMBER_TYPE, memberType.name()))).stream()
        .map(document -> GroupMemberDto.fromDocument(document).memberId())
        .toList();
  }

  @Override
  public List<GroupMemberDto> getMembersIfExists(final String groupId) {
    final var query =
        Query.of(q -> q.hasParent(h -> h.parentType(JOIN_PARENT).query(term(GROUP_ID, groupId))));
    return searchAll(query).stream().map(GroupMemberDto::fromDocument).toList();
  }

  @Override
  public boolean addMember(final String groupId, final GroupMemberDto member) {
    try {
      osClient.index(
          new IndexRequest.Builder<Map<String, Object>>()
              .index(GROUP_INDEX_NAME)
              .id(member.documentId(groupId))
              .routing(GroupDto.documentId(groupId))
              .opType(OpType.Create)
              .refresh(Refresh.True)
              .document(member.toDocument(groupId)));
      return true;
    } catch (final RuntimeException e) {
      if (OpenSearchWriterUtil.isConflict(e)) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public boolean removeMember(final String groupId, final GroupMemberDto member) {
    return osClient
            .delete(
                new DeleteRequest.Builder()
                    .index(GROUP_INDEX_NAME)
                    .id(member.documentId(groupId))
                    .routing(GroupDto.documentId(groupId))
                    .refresh(Refresh.True),
                "Could not remove member " + member.memberId() + " from group " + groupId)
            .result()
        == Result.Deleted;
  }

  @Override
  public void removeMemberFromAllGroups(final EntityType memberType, final String memberId) {
    osClient.deleteByQuery(
        and(term(MEMBER_TYPE, memberType.name()), term(MEMBER_ID, memberId)),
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
    return searchAll(query).stream()
        .map(GroupDto::fromDocument)
        .map(GroupDto::groupId)
        .collect(Collectors.toSet());
  }

  private static Query membersOf(final String groupId) {
    return Query.of(q -> q.parentId(p -> p.type(JOIN_CHILD).id(GroupDto.documentId(groupId))));
  }

  private List<Map<String, Object>> searchAll(final Query query) {
    return (List<Map<String, Object>>)
        (List)
            osClient.scrollValues(
                new SearchRequest.Builder()
                    .index(GROUP_INDEX_NAME)
                    .query(query)
                    .size(LIST_FETCH_LIMIT),
                Map.class);
  }
}
