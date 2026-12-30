/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Roles and their members in the {@code role} index, stored as join parents and children. Writes
 * refresh the index, so a change is visible to the next access check.
 */
public interface RoleRepository {

  Optional<RoleDto> get(String roleId);

  List<RoleDto> getAll();

  /** One page of the roles, ordered by role id. */
  SearchQueryResult<RoleDto> search(SearchQueryPage page);

  /** One page of the roles with the given ids, ordered by role id. */
  SearchQueryResult<RoleDto> search(SearchQueryPage page, Collection<String> roleIds);

  /**
   * Inserts the role, or replaces it when one with the same id exists; members are kept. A new role
   * starts without members, even if a deleted role with the same id left some behind.
   */
  void upsert(RoleDto role);

  /**
   * Inserts the role only if none with the same id exists, atomically, so of two concurrent callers
   * exactly one succeeds. A new role starts without members, even if a deleted role with the same
   * id left some behind.
   *
   * @return whether the role was inserted
   */
  boolean insertIfAbsent(RoleDto role);

  /**
   * Creates the role only if none with the same id exists, atomically. Unlike {@link
   * #insertIfAbsent}, members already stored under this id are kept, so writers that each create
   * the role and then add its members never delete each other's members.
   *
   * @return whether the role was created
   */
  boolean createIfAbsent(RoleDto role);

  /**
   * Replaces the fields of an existing role; its members are kept.
   *
   * @return false when the role does not exist, in which case nothing is written
   */
  boolean update(RoleDto role);

  /** Deletes the role and all its members; a no-op when the role does not exist. */
  void delete(String roleId);

  List<RoleMemberDto> getMembers(String roleId);

  /** The ids of all the role's members of the type. */
  List<String> getMemberIds(String roleId, EntityType memberType);

  /** One page of the members of the role with this type, ordered by member id. */
  SearchQueryResult<RoleMemberDto> searchMembers(
      String roleId, EntityType memberType, SearchQueryPage page);

  /**
   * The members of the role, or none when the role does not exist, so members left without their
   * role are not returned. One search, where {@link #get} and {@link #getMembers} are two.
   */
  List<RoleMemberDto> getMembersIfExists(String roleId);

  /**
   * Adds the member to the role, atomically, so of two concurrent callers exactly one succeeds.
   *
   * @return whether the member was added, false when it already was a member
   */
  boolean addMember(String roleId, RoleMemberDto member);

  /**
   * Removes the member from the role.
   *
   * @return whether the member was removed, false when it was not a member
   */
  boolean removeMember(String roleId, RoleMemberDto member);

  /** Removes the member from every role it belongs to, in one request. */
  void removeMemberFromAllRoles(EntityType memberType, String memberId);

  /** Returns the ids of the roles that any of the given members belongs to. */
  Set<String> getRoleIdsOfMembers(EntityType memberType, Collection<String> memberIds);
}
