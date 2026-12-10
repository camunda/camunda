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
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Manages the groups of Optimize's access store and their members. Deleting a group also deletes
 * its members, the authorizations it owns and its role memberships.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
@ConditionalOnExpression("'${camunda.security.authentication.oidc.groups-claim:}'.isBlank()")
public class GroupAdminService {

  private static final Set<EntityType> MEMBER_TYPES =
      Set.of(EntityType.USER, EntityType.CLIENT, EntityType.MAPPING_RULE);

  private final GroupRepository groupRepository;
  private final RoleRepository roleRepository;
  private final AuthorizationAdminService authorizationAdminService;
  private final OptimizeAdminHolders adminHolders;
  private final AccessStoreValidation validation;

  public GroupAdminService(
      final GroupRepository groupRepository,
      final RoleRepository roleRepository,
      final AuthorizationAdminService authorizationAdminService,
      final OptimizeAdminHolders adminHolders,
      final AccessStoreValidation validation) {
    this.groupRepository = groupRepository;
    this.validation = validation;
    this.roleRepository = roleRepository;
    this.authorizationAdminService = authorizationAdminService;
    this.adminHolders = adminHolders;
  }

  public List<GroupDto> getGroups() {
    return groupRepository.getAll();
  }

  public GroupDto getGroup(final String groupId) {
    return groupRepository
        .get(groupId)
        .orElseThrow(() -> new NotFoundException("Group '" + groupId + "' does not exist"));
  }

  public GroupDto createGroup(final GroupDto group) {
    AccessStoreValidation.requireNoViolations(
        validation.validateGroup(group.groupId(), group.name()));
    if (groupRepository.get(group.groupId()).isPresent()) {
      throw new OptimizeConflictException("Group '" + group.groupId() + "' already exists");
    }
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.GROUP, group.groupId());
    removeRoleMemberships(group.groupId());
    if (!groupRepository.insertIfAbsent(group)) {
      throw new OptimizeConflictException("Group '" + group.groupId() + "' already exists");
    }
    return group;
  }

  /**
   * Deletes the group, its members, the authorizations it owns and its role memberships. Rejected
   * when it is the last way to an {@code optimize-admin} holder.
   */
  public void deleteGroup(final String groupId) {
    getGroup(groupId);
    adminHolders.requireOtherHolderWhenDeleting(EntityType.GROUP, groupId);
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.GROUP, groupId);
    removeRoleMemberships(groupId);
    groupRepository.delete(groupId);
  }

  private void removeRoleMemberships(final String groupId) {
    roleRepository
        .getRoleIdsOfMembers(EntityType.GROUP, List.of(groupId))
        .forEach(
            roleId ->
                roleRepository.removeMember(roleId, new RoleMemberDto(EntityType.GROUP, groupId)));
  }

  public List<GroupMemberDto> getMembers(final String groupId) {
    getGroup(groupId);
    return groupRepository.getMembers(groupId);
  }

  public void addMember(final String groupId, final EntityType type, final String memberId) {
    getGroup(groupId);
    requireValidMember(type, memberId);
    validation.requireMemberExists(type, memberId);
    groupRepository.addMember(groupId, new GroupMemberDto(type, memberId));
  }

  public void removeMember(final String groupId, final EntityType type, final String memberId) {
    getGroup(groupId);
    requireValidMember(type, memberId);
    adminHolders.requireOtherHolderWhenRemovingMember(EntityType.GROUP, groupId, type, memberId);
    groupRepository.removeMember(groupId, new GroupMemberDto(type, memberId));
  }

  private void requireValidMember(final EntityType type, final String memberId) {
    if (type == null || !MEMBER_TYPES.contains(type)) {
      throw new BadRequestException("Member type must be one of " + MEMBER_TYPES);
    }
    AccessStoreValidation.requireNoViolations(validation.validateMembers(List.of(memberId), type));
  }
}
