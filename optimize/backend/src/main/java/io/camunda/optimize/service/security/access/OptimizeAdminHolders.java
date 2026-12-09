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
    final Set<Principal> principals =
        authorizationRepository
            .getByResourceIds(
                AuthorizationResourceType.COMPONENT,
                List.of(OPTIMIZE_ADMIN_COMPONENT, WILDCARD),
                PermissionType.ACCESS)
            .stream()
            .filter(grant -> !removed.test(grant))
            .flatMap(
                grant ->
                    principalsReachedBy(
                        new Principal(
                            StoreAuthorizationScopeAdapter.entityType(grant.ownerType()),
                            grant.ownerId())))
            .collect(Collectors.toSet());
    // a client needs no optimize grant until Authorization is enforced for clients
    return principals.stream().anyMatch(principal -> principal.type() == EntityType.CLIENT)
        || anyHoldsOptimize(principals, removed);
  }

  /**
   * Whether some of the principals also holds {@code optimize}, through any owner it resolves to at
   * request time: itself, its stored groups and its roles. Memberships that only the token decides,
   * from mapping rules or a groups claim, cannot be known here.
   */
  private boolean anyHoldsOptimize(
      final Set<Principal> principals, final Predicate<AuthorizationDto> removed) {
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
    // Roles of groups, both the principals that are groups and the stored groups of the others.
    if (!groupIds.isEmpty()) {
      roleIds.addAll(roleRepository.getRoleIdsOfMembers(EntityType.GROUP, groupIds));
    }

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
   * The principals an owner reaches: users, clients and mapping rules, or a group itself when a
   * groups claim decides its members. A missing role, group or mapping rule reaches nobody.
   */
  private Stream<Principal> principalsReachedBy(final Principal owner) {
    final String id = owner.id();
    return switch (owner.type()) {
      case USER, CLIENT -> Stream.of(owner);
      case MAPPING_RULE ->
          mappingRuleRepository.get(id).isPresent() ? Stream.of(owner) : Stream.empty();
      case GROUP -> isGroupsClaimConfigured() ? Stream.of(owner) : membersOfGroup(id);
      case ROLE -> membersOfRole(id).flatMap(this::principalsReachedBy);
      default -> Stream.empty();
    };
  }

  private Stream<Principal> membersOfRole(final String roleId) {
    return roleRepository.get(roleId).isEmpty()
        ? Stream.empty()
        : roleRepository.getMembers(roleId).stream()
            .map(member -> new Principal(member.memberType(), member.memberId()));
  }

  private Stream<Principal> membersOfGroup(final String groupId) {
    return groupRepository.get(groupId).isEmpty()
        ? Stream.empty()
        : groupRepository.getMembers(groupId).stream()
            .map(member -> new Principal(member.memberType(), member.memberId()));
  }

  private boolean isGroupsClaimConfigured() {
    return securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured();
  }

  private record Principal(EntityType type, String id) {}
}
