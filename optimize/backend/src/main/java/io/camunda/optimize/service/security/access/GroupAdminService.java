/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Manages the groups of Optimize's access store and their members. Deleting a group also deletes
 * its members, the authorizations it owns and its role memberships.
 */
@Component
@Conditional({CslAccessStoreCondition.class, OidcGroupsClaimCondition.Absent.class})
public class GroupAdminService {

  private static final Set<EntityType> MEMBER_TYPES =
      Set.of(EntityType.USER, EntityType.CLIENT, EntityType.MAPPING_RULE);

  private final GroupRepository groupRepository;
  private final RoleRepository roleRepository;
  private final TenantRepository tenantRepository;
  private final AuthorizationAdminService authorizationAdminService;
  private final AccessStoreValidation validation;

  public GroupAdminService(
      final GroupRepository groupRepository,
      final RoleRepository roleRepository,
      final TenantRepository tenantRepository,
      final AuthorizationAdminService authorizationAdminService,
      final AccessStoreValidation validation) {
    this.groupRepository = groupRepository;
    this.roleRepository = roleRepository;
    this.tenantRepository = tenantRepository;
    this.authorizationAdminService = authorizationAdminService;
    this.validation = validation;
  }

  public SearchQueryResult<GroupDto> getGroups(final SearchQueryRequest query) {
    return groupRepository.search(SearchQueryRequest.pageOf(query));
  }

  public GroupDto getGroup(final String groupId) {
    return groupRepository.get(groupId).orElseThrow(() -> notFound(groupId));
  }

  public GroupDto createGroup(final GroupDto group) {
    AccessStoreValidation.requireNoViolations(
        validation.validateGroup(group.groupId(), group.name()));
    if (groupRepository.get(group.groupId()).isPresent()) {
      throw new OptimizeConflictException("Group '" + group.groupId() + "' already exists");
    }
    // a grant or membership racing a delete of this id can outlive it; a new group must not
    // inherit it. A create of the same id racing this one passes the check above too, so this can
    // strip what that create already set up; that fails closed, and the insert rejects one of them
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.GROUP, group.groupId());
    removeMemberships(group.groupId());
    if (!groupRepository.insertIfAbsent(group)) {
      throw new OptimizeConflictException("Group '" + group.groupId() + "' already exists");
    }
    return group;
  }

  /** Replaces the name and description of the group; its members and authorizations are kept. */
  public GroupDto updateGroup(final GroupDto group) {
    AccessStoreValidation.requireNoViolations(
        validation.validateGroup(group.groupId(), group.name()));
    if (!groupRepository.update(group)) {
      throw notFound(group.groupId());
    }
    return group;
  }

  /**
   * Deletes the group, its members, the authorizations it owns and its role and tenant memberships.
   */
  public void deleteGroup(final String groupId) {
    getGroup(groupId);
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.GROUP, groupId);
    removeMemberships(groupId);
    groupRepository.delete(groupId);
  }

  private void removeMemberships(final String groupId) {
    roleRepository.removeMemberFromAllRoles(EntityType.GROUP, groupId);
    tenantRepository.removeMemberFromAllTenants(EntityType.GROUP, groupId);
  }

  public SearchQueryResult<GroupMemberDto> getMembers(
      final String groupId, final EntityType memberType, final SearchQueryRequest query) {
    getGroup(groupId);
    return groupRepository.searchMembers(groupId, memberType, SearchQueryRequest.pageOf(query));
  }

  /** The ids of all the group's members of the type, to read them in full from their own index. */
  public List<String> getMemberIds(final String groupId, final EntityType memberType) {
    getGroup(groupId);
    return groupRepository.getMembers(groupId).stream()
        .filter(member -> member.memberType() == memberType)
        .map(GroupMemberDto::memberId)
        .toList();
  }

  public void addMember(final String groupId, final EntityType type, final String memberId) {
    getGroup(groupId);
    requireValidMember(type, memberId);
    validation.requireMemberExists(type, memberId);
    if (!groupRepository.addMember(groupId, new GroupMemberDto(type, memberId))) {
      throw new OptimizeConflictException(
          "'" + memberId + "' is already a member of group '" + groupId + "'");
    }
  }

  public void removeMember(final String groupId, final EntityType type, final String memberId) {
    getGroup(groupId);
    requireMemberType(type);
    if (!groupRepository.removeMember(groupId, new GroupMemberDto(type, memberId))) {
      throw new NotFoundException("'" + memberId + "' is not a member of group '" + groupId + "'");
    }
  }

  private void requireValidMember(final EntityType type, final String memberId) {
    requireMemberType(type);
    AccessStoreValidation.requireNoViolations(validation.validateMembers(List.of(memberId), type));
  }

  // removal takes the stored id as it is: an id the current id pattern no longer allows must stay
  // removable
  private static void requireMemberType(final EntityType type) {
    if (type == null || !MEMBER_TYPES.contains(type)) {
      throw new BadRequestException("Member type must be one of " + MEMBER_TYPES);
    }
  }

  private static NotFoundException notFound(final String groupId) {
    return new NotFoundException("Group '" + groupId + "' does not exist");
  }
}
