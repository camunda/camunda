/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.ADMIN_ROLE_ID;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_COMPONENT;

import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The roles, groups and mapping rules that {@code camunda.security.initialization} seeds on the
 * first start after the upgrade, with the Optimize components each one ends up granting. The seed
 * only creates what is missing and adds its members and grants to what exists, so an entity the
 * migration created under the same id would mix both sides' members and grants.
 */
public record SeededAccess(
    Map<String, Set<String>> roles,
    Map<String, Set<String>> groups,
    Map<String, SeededMappingRule> mappingRules) {

  private static final Set<String> ALL_COMPONENTS =
      Set.of(OPTIMIZE_COMPONENT, OPTIMIZE_ADMIN_COMPONENT);

  public static SeededAccess none() {
    return new SeededAccess(Map.of(), Map.of(), Map.of());
  }

  public static SeededAccess from(final InitializationConfiguration initialization) {
    final Map<String, Set<String>> direct = new HashMap<>();
    for (final ConfiguredAuthorization grant : initialization.getAuthorizations()) {
      if (grant.resourceType() == AuthorizationResourceType.COMPONENT
          && grant.permissions() != null
          && grant.permissions().contains(PermissionType.ACCESS)) {
        direct
            .computeIfAbsent(key(grant.ownerType(), grant.ownerId()), ignored -> new HashSet<>())
            .addAll(components(grant.resourceId()));
      }
    }

    final Map<String, Set<String>> roles = new HashMap<>();
    // members that are a group or mapping rule, by the roles they are in
    final Map<String, Set<String>> rolesOf = new HashMap<>();
    initialization
        .getRoles()
        .forEach(
            role -> {
              roles.put(
                  role.roleId(), directOf(direct, AuthorizationOwnerType.ROLE, role.roleId()));
              addRoleOf(rolesOf, AuthorizationOwnerType.GROUP, role.groups(), role.roleId());
              addRoleOf(
                  rolesOf, AuthorizationOwnerType.MAPPING_RULE, role.mappingRules(), role.roleId());
            });
    final var adminMembers = initialization.getDefaultRoles().get(ADMIN_ROLE_ID);
    if (adminMembers != null) {
      roles.put(ADMIN_ROLE_ID, ALL_COMPONENTS);
      adminMembers.forEach(
          (kind, ids) -> {
            final String normalized = kind.toLowerCase(Locale.ROOT).replaceAll("[-.]", "");
            if (normalized.equals("groups")) {
              addRoleOf(rolesOf, AuthorizationOwnerType.GROUP, ids, ADMIN_ROLE_ID);
            } else if (normalized.equals("mappingrules")) {
              addRoleOf(rolesOf, AuthorizationOwnerType.MAPPING_RULE, ids, ADMIN_ROLE_ID);
            }
          });
    }

    final Map<String, Set<String>> groups = new HashMap<>();
    final Map<String, Set<String>> groupsOfRule = new HashMap<>();
    initialization
        .getGroups()
        .forEach(
            group -> {
              if (group.roles() != null) {
                group
                    .roles()
                    .forEach(
                        roleId ->
                            addRoleOf(
                                rolesOf,
                                AuthorizationOwnerType.GROUP,
                                List.of(group.groupId()),
                                roleId));
              }
              if (group.mappingRules() != null) {
                group
                    .mappingRules()
                    .forEach(
                        ruleId ->
                            groupsOfRule
                                .computeIfAbsent(ruleId, ignored -> new HashSet<>())
                                .add(group.groupId()));
              }
            });
    initialization
        .getGroups()
        .forEach(
            group ->
                groups.put(
                    group.groupId(),
                    accessOf(
                        direct, roles, rolesOf, AuthorizationOwnerType.GROUP, group.groupId())));

    final Map<String, SeededMappingRule> mappingRules = new HashMap<>();
    initialization
        .getMappingRules()
        .forEach(
            rule -> {
              final Set<String> access =
                  accessOf(
                      direct,
                      roles,
                      rolesOf,
                      AuthorizationOwnerType.MAPPING_RULE,
                      rule.mappingRuleId());
              groupsOfRule
                  .getOrDefault(rule.mappingRuleId(), Set.of())
                  .forEach(groupId -> access.addAll(groups.getOrDefault(groupId, Set.of())));
              mappingRules.put(
                  rule.mappingRuleId(),
                  new SeededMappingRule(rule.claimName(), rule.claimValue(), Set.copyOf(access)));
            });

    return new SeededAccess(Map.copyOf(roles), Map.copyOf(groups), Map.copyOf(mappingRules));
  }

  private static Set<String> accessOf(
      final Map<String, Set<String>> direct,
      final Map<String, Set<String>> roles,
      final Map<String, Set<String>> rolesOf,
      final AuthorizationOwnerType type,
      final String id) {
    final Set<String> access = new HashSet<>(directOf(direct, type, id));
    rolesOf
        .getOrDefault(key(type, id), Set.of())
        .forEach(roleId -> access.addAll(roles.getOrDefault(roleId, Set.of())));
    return access;
  }

  private static void addRoleOf(
      final Map<String, Set<String>> rolesOf,
      final AuthorizationOwnerType type,
      final Collection<String> memberIds,
      final String roleId) {
    if (memberIds == null) {
      return;
    }
    memberIds.forEach(
        id -> rolesOf.computeIfAbsent(key(type, id), ignored -> new HashSet<>()).add(roleId));
  }

  private static Set<String> directOf(
      final Map<String, Set<String>> direct, final AuthorizationOwnerType type, final String id) {
    return Set.copyOf(direct.getOrDefault(key(type, id), Set.of()));
  }

  private static Set<String> components(final String resourceId) {
    if ("*".equals(resourceId)) {
      return ALL_COMPONENTS;
    }
    return ALL_COMPONENTS.contains(resourceId) ? Set.of(resourceId) : Set.of();
  }

  private static String key(final AuthorizationOwnerType type, final String id) {
    return type.name() + ":" + id;
  }

  /** A seeded mapping rule: the claim it matches and the components it ends up granting. */
  public record SeededMappingRule(String claimName, String claimValue, Set<String> access) {}
}
