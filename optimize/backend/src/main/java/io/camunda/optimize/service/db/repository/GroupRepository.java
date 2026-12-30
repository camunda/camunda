/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Groups and their members in the {@code group} index, stored as join parents and children. Writes
 * refresh the index, so a change is visible to the next access check.
 */
public interface GroupRepository {

  Optional<GroupDto> get(String groupId);

  List<GroupDto> getAll();

  /** One page of the groups, ordered by group id. */
  SearchQueryResult<GroupDto> search(SearchQueryPage page);

  /**
   * Inserts the group, or replaces it when one with the same id exists; members are kept. A new
   * group starts without members, even if a deleted group with the same id left some behind.
   */
  void upsert(GroupDto group);

  /**
   * Inserts the group only if none with the same id exists, atomically, so of two concurrent
   * callers exactly one succeeds. A new group starts without members, even if a deleted group with
   * the same id left some behind.
   *
   * @return whether the group was inserted
   */
  boolean insertIfAbsent(GroupDto group);

  /**
   * Creates the group only if none with the same id exists, atomically. Unlike {@link
   * #insertIfAbsent}, members already stored under this id are kept, so writers that each create
   * the group and then add its members never delete each other's members.
   *
   * @return whether the group was created
   */
  boolean createIfAbsent(GroupDto group);

  /**
   * Replaces the fields of an existing group; its members are kept.
   *
   * @return false when the group does not exist, in which case nothing is written
   */
  boolean update(GroupDto group);

  /** Deletes the group and all its members; a no-op when the group does not exist. */
  void delete(String groupId);

  List<GroupMemberDto> getMembers(String groupId);

  /** The ids of all the group's members of the type. */
  List<String> getMemberIds(String groupId, EntityType memberType);

  /** One page of the members of the group with this type, ordered by member id. */
  SearchQueryResult<GroupMemberDto> searchMembers(
      String groupId, EntityType memberType, SearchQueryPage page);

  /**
   * The members of the group, or none when the group does not exist, so members left without their
   * group are not returned. One search, where {@link #get} and {@link #getMembers} are two.
   */
  List<GroupMemberDto> getMembersIfExists(String groupId);

  /**
   * @return false when the member already belonged to the group, which is left unchanged
   */
  boolean addMember(String groupId, GroupMemberDto member);

  /**
   * @return false when the member did not belong to the group
   */
  boolean removeMember(String groupId, GroupMemberDto member);

  /** Removes the member from every group it belongs to, in one request. */
  void removeMemberFromAllGroups(EntityType memberType, String memberId);

  /** Returns the ids of the groups that any of the given members belongs to. */
  Set<String> getGroupIdsOfMembers(EntityType memberType, Collection<String> memberIds);
}
