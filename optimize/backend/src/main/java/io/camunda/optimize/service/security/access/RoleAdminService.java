/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.rest.Page;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Manages the roles of Optimize's access store and their members. Deleting a role also deletes its
 * members and the authorizations it owns, as the Orchestration Cluster does, so a role recreated
 * with the same id does not inherit old grants.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class RoleAdminService {

  private static final Set<EntityType> MEMBER_TYPES =
      Set.of(EntityType.USER, EntityType.CLIENT, EntityType.GROUP, EntityType.MAPPING_RULE);

  private final RoleRepository roleRepository;
  private final AuthorizationAdminService authorizationAdminService;
  private final OptimizeAdminHolders adminHolders;
  private final AccessStoreValidation validation;

  public RoleAdminService(
      final RoleRepository roleRepository,
      final AuthorizationAdminService authorizationAdminService,
      final OptimizeAdminHolders adminHolders,
      final AccessStoreValidation validation) {
    this.roleRepository = roleRepository;
    this.validation = validation;
    this.authorizationAdminService = authorizationAdminService;
    this.adminHolders = adminHolders;
  }

  public Page<RoleDto> getRoles(final PaginationRequestDto pagination) {
    return roleRepository.search(offsetOf(pagination), limitOf(pagination));
  }

  public RoleDto getRole(final String roleId) {
    return roleRepository
        .get(roleId)
        .orElseThrow(() -> new NotFoundException("Role '" + roleId + "' does not exist"));
  }

  public RoleDto createRole(final RoleDto role) {
    AccessStoreValidation.requireNoViolations(validation.validateRole(role.roleId(), role.name()));
    if (roleRepository.get(role.roleId()).isPresent()) {
      throw new OptimizeConflictException("Role '" + role.roleId() + "' already exists");
    }
    // a grant racing a delete of this id can outlive it; a new role must not inherit it
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.ROLE, role.roleId());
    if (!roleRepository.insertIfAbsent(role)) {
      throw new OptimizeConflictException("Role '" + role.roleId() + "' already exists");
    }
    return role;
  }

  /**
   * Deletes the role, its members and the authorizations it owns. Rejected for the {@code admin}
   * role.
   */
  public void deleteRole(final String roleId) {
    getRole(roleId);
    adminHolders.requireNotAdminRole(roleId);
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.ROLE, roleId);
    roleRepository.delete(roleId);
  }

  public Page<RoleMemberDto> getMembers(
      final String roleId, final PaginationRequestDto pagination) {
    getRole(roleId);
    return roleRepository.searchMembers(roleId, offsetOf(pagination), limitOf(pagination));
  }

  public void addMember(final String roleId, final EntityType memberType, final String memberId) {
    getRole(roleId);
    requireValidMember(memberType, memberId);
    validation.requireMemberExists(memberType, memberId);
    if (!roleRepository.addMember(roleId, new RoleMemberDto(memberType, memberId))) {
      throw new OptimizeConflictException(
          "'" + memberId + "' is already a member of role '" + roleId + "'");
    }
  }

  public void removeMember(
      final String roleId, final EntityType memberType, final String memberId) {
    getRole(roleId);
    requireValidMember(memberType, memberId);
    if (!roleRepository.removeMember(roleId, new RoleMemberDto(memberType, memberId))) {
      throw new NotFoundException("'" + memberId + "' is not a member of role '" + roleId + "'");
    }
  }

  private static int offsetOf(final PaginationRequestDto pagination) {
    return Optional.ofNullable(pagination.getOffset())
        .orElse(AccessStoreValidation.DEFAULT_PAGE_OFFSET);
  }

  private static int limitOf(final PaginationRequestDto pagination) {
    return Optional.ofNullable(pagination.getLimit())
        .orElse(AccessStoreValidation.DEFAULT_PAGE_LIMIT);
  }

  private void requireValidMember(final EntityType memberType, final String memberId) {
    if (memberType == null || !MEMBER_TYPES.contains(memberType)) {
      throw new BadRequestException("Member type must be one of " + MEMBER_TYPES);
    }
    AccessStoreValidation.requireNoViolations(
        validation.validateMembers(List.of(memberId), memberType));
  }
}
