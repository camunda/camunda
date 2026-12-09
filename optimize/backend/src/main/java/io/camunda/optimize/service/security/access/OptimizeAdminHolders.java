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
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks that some user, group, role or mapping rule holds both {@code optimize} and {@code
 * optimize-admin}, because otherwise nobody could use the admin API to grant access any more. It is
 * checked at startup.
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
        // filter out those not having the optimize admin grant and those that are being removed
        .filter(grant -> grantsAccess(grant, OPTIMIZE_ADMIN_COMPONENT) && !removed.test(grant))
        // check that at least one of the grants is associated with a user, client, non empty group,
        // non empty role
        // or mapping rule and holds the optimize grant
        .anyMatch(admin -> reachesSomeone(admin) && holdsOptimizeAuthorization(admin, removed));
  }

  /**
   * Whether some principal that the admin grant reaches also holds {@code optimize}, through any
   * owner it resolves to at request time: itself, its stored groups and its roles. Memberships that
   * only the token decides, from mapping rules or a groups claim, cannot be known here.
   */
  private boolean holdsOptimizeAuthorization(
      final AuthorizationDto admin, final Predicate<AuthorizationDto> removed) {
    // all of the nodes reached by the admin grant must be checked for optimize grants
    return principalsReachedBy(
            new Principal(
                StoreAuthorizationScopeAdapter.entityType(admin.ownerType()), admin.ownerId()))
        .distinct()
        // a client needs no optimize grant until Authorization is enforced for clients
        .anyMatch(
            principal ->
                principal.type() == EntityType.CLIENT || holdsOptimize(principal, removed));
  }

  /**
   * The principals an owner reaches: users, clients and mapping rules, or a group itself when a
   * groups claim decides its members.
   */
  private Stream<Principal> principalsReachedBy(final Principal owner) {
    return switch (owner.type()) {
      case USER, CLIENT, MAPPING_RULE -> Stream.of(owner);
      case GROUP ->
          isGroupsClaimConfigured()
              ? Stream.of(owner)
              : groupRepository.getMembers(owner.id()).stream()
                  .map(member -> new Principal(member.memberType(), member.memberId()));
      case ROLE ->
          roleRepository.getMembers(owner.id()).stream()
              .map(member -> new Principal(member.memberType(), member.memberId()))
              .flatMap(this::principalsReachedBy);
      default -> Stream.empty();
    };
  }

  private boolean holdsOptimize(
      final Principal principal, final Predicate<AuthorizationDto> removed) {
    return authorizationRepository
        .getByOwners(AuthorizationResourceType.COMPONENT, ownersOf(principal))
        .stream()
        .anyMatch(grant -> grantsAccess(grant, OPTIMIZE_COMPONENT) && !removed.test(grant));
  }

  /** The owners whose grants the principal gets */
  private Map<AuthorizationOwnerType, Set<String>> ownersOf(final Principal principal) {
    final List<String> self = List.of(principal.id());
    // Find the groups the principal belongs to.
    final Set<String> groupIds;
    if (principal.type() == EntityType.GROUP) {
      groupIds = Set.of(principal.id());
    } else if (isGroupsClaimConfigured()) {
      groupIds = Set.of();
    } else {
      groupIds = groupRepository.getGroupIdsOfMembers(principal.type(), self);
    }
    // Find the roles the principal belongs to directly.
    final Set<String> roleIds =
        new HashSet<>(roleRepository.getRoleIdsOfMembers(principal.type(), self));
    // Also find the roles the principal gets through its groups.
    if (principal.type() != EntityType.GROUP) {
      roleIds.addAll(roleRepository.getRoleIdsOfMembers(EntityType.GROUP, groupIds));
    }

    final Map<AuthorizationOwnerType, Set<String>> owners = new HashMap<>();
    owners.put(AuthorizationOwnerType.GROUP, groupIds);
    owners.put(AuthorizationOwnerType.ROLE, roleIds);
    switch (principal.type()) {
      case USER -> owners.put(AuthorizationOwnerType.USER, Set.of(principal.id()));
      case MAPPING_RULE -> owners.put(AuthorizationOwnerType.MAPPING_RULE, Set.of(principal.id()));
      default -> {}
    }
    return owners;
  }

  private boolean isGroupsClaimConfigured() {
    return securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured();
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

  private record Principal(EntityType type, String id) {}
}
