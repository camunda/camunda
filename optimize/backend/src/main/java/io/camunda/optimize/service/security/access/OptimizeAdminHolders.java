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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks that some user, group, role or mapping rule holds both {@code optimize} and {@code
 * optimize-admin}, because otherwise nobody could use the admin API to grant access any more. It is
 * checked at startup.
 *
 * <p>Only the grants of {@code optimize-admin} are read, and the grants of their owners are read in
 * one batch, so the cost does not grow with the number of users.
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
    return existAtLeastOneAdminAfterNodeRemoval(removed, null);
  }

  /**
   * Like {@link #existAtLeastOneAdminAfterNodeRemoval(Predicate)}, and also without the group or
   * role being removed, so the members it passed on to others no longer count.
   */
  boolean existAtLeastOneAdminAfterNodeRemoval(
      final Predicate<AuthorizationDto> removed,
      final EntityType removedType,
      final String removedId) {
    return existAtLeastOneAdminAfterNodeRemoval(removed, new Principal(removedType, removedId));
  }

  /** {@code removedNode} is the group or role being removed, or null when only grants are. */
  private boolean existAtLeastOneAdminAfterNodeRemoval(
      final Predicate<AuthorizationDto> removed, final Principal removedNode) {
    final Set<Principal> owners =
        authorizationRepository
            .getByResourceIds(
                AuthorizationResourceType.COMPONENT,
                List.of(OPTIMIZE_ADMIN_COMPONENT, WILDCARD),
                PermissionType.ACCESS)
            .stream()
            .filter(grant -> !removed.test(grant))
            .map(
                grant ->
                    new Principal(
                        StoreAuthorizationScopeAdapter.entityType(grant.ownerType()),
                        grant.ownerId()))
            .collect(Collectors.toSet());
    final Set<Principal> principals = principalsReachedBy(owners, removedNode);
    // a client needs no optimize grant until Authorization is enforced for clients
    return principals.stream().anyMatch(principal -> principal.type() == EntityType.CLIENT)
        || anyHoldsOptimize(principals, removed, removedNode);
  }

  /**
   * Whether some of the principals also holds {@code optimize}, through any owner it resolves to at
   * request time: itself, its stored groups and its roles. Memberships that only the token decides,
   * from mapping rules or a groups claim, cannot be known here.
   */
  private boolean anyHoldsOptimize(
      final Set<Principal> principals,
      final Predicate<AuthorizationDto> removed,
      final Principal removedNode) {
    final Map<EntityType, Set<String>> idsByType =
        principals.stream()
            .collect(
                Collectors.groupingBy(
                    Principal::type, Collectors.mapping(Principal::id, Collectors.toSet())));

    final Set<String> groupIds = new HashSet<>();
    final Set<String> roleIds = new HashSet<>();
    idsByType.forEach(
        (type, ids) -> {
          if (type == EntityType.GROUP) {
            groupIds.addAll(ids);
            return;
          }
          if (!isGroupsClaimConfigured()) {
            groupIds.addAll(groupRepository.getGroupIdsOfMembers(type, ids));
          }
          roleIds.addAll(roleRepository.getRoleIdsOfMembers(type, ids));
        });
    // A removed group no longer passes its roles on to its members.
    groupIds.removeIf(id -> new Principal(EntityType.GROUP, id).equals(removedNode));
    // Roles of groups, both the principals that are groups and the stored groups of the others.
    if (!groupIds.isEmpty()) {
      roleIds.addAll(roleRepository.getRoleIdsOfMembers(EntityType.GROUP, groupIds));
    }

    roleIds.removeIf(id -> new Principal(EntityType.ROLE, id).equals(removedNode));

    final Map<AuthorizationOwnerType, Set<String>> owners =
        Map.of(
            AuthorizationOwnerType.GROUP,
            groupIds,
            AuthorizationOwnerType.ROLE,
            roleIds,
            AuthorizationOwnerType.USER,
            idsByType.getOrDefault(EntityType.USER, Set.of()),
            AuthorizationOwnerType.MAPPING_RULE,
            idsByType.getOrDefault(EntityType.MAPPING_RULE, Set.of()));
    return authorizationRepository
        .getByOwnersAndResourceIds(
            AuthorizationResourceType.COMPONENT,
            owners,
            List.of(OPTIMIZE_COMPONENT, WILDCARD),
            PermissionType.ACCESS)
        .stream()
        .anyMatch(grant -> !removed.test(grant));
  }

  /**
   * The principals the owners reach: users, clients and mapping rules, or a group itself when a
   * groups claim decides its members. A missing role, group or mapping rule reaches nobody. Each
   * owner is expanded once, however many grants or roles lead to it.
   */
  private Set<Principal> principalsReachedBy(
      final Set<Principal> owners, final Principal removedNode) {
    final Set<Principal> reached = new HashSet<>();
    final Set<Principal> visited = new HashSet<>();
    final Deque<Principal> pending = new ArrayDeque<>(owners);
    while (!pending.isEmpty()) {
      final Principal owner = pending.pop();
      if (!visited.add(owner)) {
        continue;
      }
      switch (owner.type()) {
        case USER, CLIENT -> reached.add(owner);
        case MAPPING_RULE -> {
          if (mappingRuleRepository.get(owner.id()).isPresent()) {
            reached.add(owner);
          }
        }
        case GROUP -> {
          if (isGroupsClaimConfigured()) {
            reached.add(owner);
          } else {
            membersOfGroup(owner.id(), removedNode).forEach(pending::push);
          }
        }
        case ROLE -> membersOfRole(owner.id(), removedNode).forEach(pending::push);
        default -> {}
      }
    }
    return reached;
  }

  private Stream<Principal> membersOfRole(final String roleId, final Principal removedNode) {
    return roleRepository.getMembersIfExists(roleId).stream()
        .map(member -> new Principal(member.memberType(), member.memberId()))
        .filter(member -> !member.equals(removedNode));
  }

  private Stream<Principal> membersOfGroup(final String groupId, final Principal removedNode) {
    return groupRepository.getMembersIfExists(groupId).stream()
        .map(member -> new Principal(member.memberType(), member.memberId()))
        .filter(member -> !member.equals(removedNode));
  }

  private boolean isGroupsClaimConfigured() {
    return securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured();
  }

  private record Principal(EntityType type, String id) {}
}
