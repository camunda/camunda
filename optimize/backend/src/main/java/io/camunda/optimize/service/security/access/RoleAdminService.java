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
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Manages the roles of Optimize's access store and their members. Deleting a role also deletes its
 * members, the authorizations it owns and its tenant memberships, as the Orchestration Cluster
 * does, so a role recreated with the same id does not inherit old grants or tenants.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class RoleAdminService {

  private static final Set<EntityType> MEMBER_TYPES =
      Set.of(EntityType.USER, EntityType.CLIENT, EntityType.GROUP, EntityType.MAPPING_RULE);

  private final RoleRepository roleRepository;
  private final TenantRepository tenantRepository;
  private final AuthorizationAdminService authorizationAdminService;
  private final OptimizeAdminHolders adminHolders;
  private final AccessStoreValidation validation;

  public RoleAdminService(
      final RoleRepository roleRepository,
      final TenantRepository tenantRepository,
      final AuthorizationAdminService authorizationAdminService,
      final OptimizeAdminHolders adminHolders,
      final AccessStoreValidation validation) {
    this.roleRepository = roleRepository;
    this.tenantRepository = tenantRepository;
    this.validation = validation;
    this.authorizationAdminService = authorizationAdminService;
    this.adminHolders = adminHolders;
  }

  public SearchQueryResult<RoleDto> getRoles(final SearchQueryRequest query) {
    return roleRepository.search(SearchQueryRequest.pageOf(query));
  }

  /** One page of the roles with the given ids, such as the members of a tenant. */
  public SearchQueryResult<RoleDto> getRoles(
      final Collection<String> roleIds, final SearchQueryRequest query) {
    return roleRepository.search(SearchQueryRequest.pageOf(query), roleIds);
  }

  public RoleDto getRole(final String roleId) {
    return roleRepository.get(roleId).orElseThrow(() -> notFound(roleId));
  }

  public RoleDto createRole(final RoleDto role) {
    AccessStoreValidation.requireNoViolations(validation.validateRole(role.roleId(), role.name()));
    if (roleRepository.get(role.roleId()).isPresent()) {
      throw new OptimizeConflictException("Role '" + role.roleId() + "' already exists");
    }
    // a grant or tenant membership racing a delete of this id can outlive it; a new role must not
    // inherit it. A create of the same id racing this one passes the check above too, so this can
    // strip what that create already set up; that fails closed, and the insert rejects one of them
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.ROLE, role.roleId());
    tenantRepository.removeMemberFromAllTenants(EntityType.ROLE, role.roleId());
    if (!roleRepository.insertIfAbsent(role)) {
      throw new OptimizeConflictException("Role '" + role.roleId() + "' already exists");
    }
    return role;
  }

  /** Replaces the name and description of the role; its members and authorizations are kept. */
  public RoleDto updateRole(final RoleDto role) {
    AccessStoreValidation.requireNoViolations(validation.validateRole(role.roleId(), role.name()));
    if (!roleRepository.update(role)) {
      throw notFound(role.roleId());
    }
    return role;
  }

  /**
   * Deletes the role, its members, the authorizations it owns and its tenant memberships. Rejected
   * for the {@code admin} role.
   */
  public void deleteRole(final String roleId) {
    getRole(roleId);
    adminHolders.requireNotAdminRole(roleId);
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.ROLE, roleId);
    tenantRepository.removeMemberFromAllTenants(EntityType.ROLE, roleId);
    roleRepository.delete(roleId);
  }

  public SearchQueryResult<RoleMemberDto> getMembers(
      final String roleId, final EntityType memberType, final SearchQueryRequest query) {
    getRole(roleId);
    return roleRepository.searchMembers(roleId, memberType, SearchQueryRequest.pageOf(query));
  }

  /** The ids of all the role's members of the type, to read them in full from their own index. */
  public List<String> getMemberIds(final String roleId, final EntityType memberType) {
    getRole(roleId);
    return roleRepository.getMembers(roleId).stream()
        .filter(member -> member.memberType() == memberType)
        .map(RoleMemberDto::memberId)
        .toList();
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
    requireMemberType(memberType);
    if (!roleRepository.removeMember(roleId, new RoleMemberDto(memberType, memberId))) {
      throw new NotFoundException("'" + memberId + "' is not a member of role '" + roleId + "'");
    }
  }

  private void requireValidMember(final EntityType memberType, final String memberId) {
    requireMemberType(memberType);
    AccessStoreValidation.requireNoViolations(
        validation.validateMembers(List.of(memberId), memberType));
  }

  // removal takes the stored id as it is: an id the current id pattern no longer allows must stay
  // removable
  private static void requireMemberType(final EntityType memberType) {
    if (memberType == null || !MEMBER_TYPES.contains(memberType)) {
      throw new BadRequestException("Member type must be one of " + MEMBER_TYPES);
    }
  }

  private static NotFoundException notFound(final String roleId) {
    return new NotFoundException("Role '" + roleId + "' does not exist");
  }
}
