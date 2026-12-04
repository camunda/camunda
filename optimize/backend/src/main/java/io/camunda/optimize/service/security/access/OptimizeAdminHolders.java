/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_COMPONENT;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks that some user, group, role or mapping rule holds both {@code optimize} and {@code
 * optimize-admin}, because otherwise nobody could use the admin API to grant access any more. It is
 * checked at startup and before every change that could remove the last holder.
 *
 * <p>Only the grants of {@code optimize-admin} are read, and for each of their owners its own
 * grants, so the cost does not grow with the number of users.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class OptimizeAdminHolders {

  private static final String WILDCARD = "*";

  private final AuthorizationRepository authorizationRepository;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final MappingRuleRepository mappingRuleRepository;
  private final CamundaSecurityLibraryProperties securityProperties;

  public OptimizeAdminHolders(
      final AuthorizationRepository authorizationRepository,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final MappingRuleRepository mappingRuleRepository,
      final CamundaSecurityLibraryProperties securityProperties) {
    this.authorizationRepository = authorizationRepository;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.mappingRuleRepository = mappingRuleRepository;
    this.securityProperties = securityProperties;
  }

  public void requireOtherHolderWhenRevoking(final AuthorizationDto revoked) {
    requireOtherHolderOrThrow(grant -> grant.id().equals(revoked.id()));
  }

  /** Deleting a role, group or mapping rule deletes its grants. */
  public void requireOtherHolderWhenDeleting(final EntityType type, final String id) {
    requireOtherHolderOrThrow(
        grant ->
            StoreAuthorizationScopeAdapter.entityType(grant.ownerType()) == type
                && grant.ownerId().equals(id));
  }

  public void requireOtherHolderWhenRemovingMember(
      final EntityType parentType,
      final String parentId,
      final EntityType memberType,
      final String memberId) {
    final boolean lastMember =
        parentType == EntityType.ROLE
            ? roleRepository.getMembers(parentId).stream()
                .allMatch(m -> m.memberType() == memberType && m.memberId().equals(memberId))
            : groupRepository.getMembers(parentId).stream()
                .allMatch(m -> m.memberType() == memberType && m.memberId().equals(memberId));
    // a role or group without members holds nothing, which is the same as deleting it
    if (lastMember) {
      requireOtherHolderWhenDeleting(parentType, parentId);
    }
  }

  private void requireOtherHolderOrThrow(final Predicate<AuthorizationDto> removed) {
    if (!existAtLeastOneAdminAfterNodeRemoval(removed)) {
      throw new BadRequestException(
          String.format(
              """
              Revoking this grant would remove the last holder of both
              %s and %s
              so nobody could grant access any more""",
              OPTIMIZE_COMPONENT, OPTIMIZE_ADMIN_COMPONENT));
    }
  }

  /** Whether somebody holds both {@code optimize} and {@code optimize-admin}. */
  boolean existAtLeastOneAdmin() {
    return existAtLeastOneAdminAfterNodeRemoval(grant -> false);
  }

  /**
   * Whether somebody holds both {@code optimize} and {@code optimize-admin}, after the grant that
   * {@code removed} matches has been taken away.
   */
  boolean existAtLeastOneAdminAfterNodeRemoval(final Predicate<AuthorizationDto> removed) {
    return authorizationRepository
        // get all authorization entities of optimize-admin
        .getByResourceIds(
            AuthorizationResourceType.COMPONENT, List.of(OPTIMIZE_ADMIN_COMPONENT, WILDCARD))
        .stream()
        // filter out those not having the optimize grant and those that are being removed
        .filter(grant -> grantsAccess(grant, OPTIMIZE_ADMIN_COMPONENT) && !removed.test(grant))
        // check that at least one of the owers is a user, client, non empty group, non empty role
        // or mapping rule
        .anyMatch(admin -> reachesSomeone(admin) && holdsOptimizeAuthorization(admin, removed));
  }

  private boolean holdsOptimizeAuthorization(
      final AuthorizationDto admin, final Predicate<AuthorizationDto> removed) {
    // a client needs no optimize grant until Authorization is enforced for clients
    if (admin.ownerType() == AuthorizationOwnerType.CLIENT) {
      return true;
    }
    return authorizationRepository
        .getByOwners(
            AuthorizationResourceType.COMPONENT, Map.of(admin.ownerType(), Set.of(admin.ownerId())))
        .stream()
        .anyMatch(grant -> grantsAccess(grant, OPTIMIZE_COMPONENT) && !removed.test(grant));
  }

  private static boolean grantsAccess(final AuthorizationDto grant, final String component) {
    return grant.permissionTypes().contains(PermissionType.ACCESS)
        && (component.equals(grant.resourceId()) || WILDCARD.equals(grant.resourceId()));
  }

  private boolean reachesSomeone(final AuthorizationDto grant) {
    final String id = grant.ownerId();
    return switch (grant.ownerType()) {
      case USER, CLIENT -> true;
      case MAPPING_RULE -> mappingRuleRepository.get(id).isPresent();
      // with a groups claim, group members live in the identity provider and cannot be checked
      case GROUP ->
          securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured()
              || (groupRepository.get(id).isPresent() && !groupRepository.getMembers(id).isEmpty());
      case ROLE -> roleRepository.get(id).isPresent() && !roleRepository.getMembers(id).isEmpty();
      default -> false;
    };
  }
}
