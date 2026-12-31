/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_COMPONENT;

import io.camunda.optimize.service.security.migration.Plan.Member;
import io.camunda.optimize.service.security.migration.Plan.ParentKind;
import io.camunda.optimize.service.security.migration.mi.Mi;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * What each Management Identity user, client and mapping rule can do before the upgrade, and what
 * the store grants it after, so an operator can review every principal whose access changes.
 *
 * <p>Before follows Management Identity: a role with {@code write:*} on Optimize gives access, a
 * configured admin role makes an admin, a tenant member sees the tenant, and a client sees every
 * tenant, as the public API checks no tenant for it. After follows the store: a principal holds the
 * grants and tenants of itself, its roles and its groups.
 */
final class AccessReport {

  static final String ALL_TENANTS = "*";

  private final Snapshot snapshot;
  private final Plan plan;
  private final MigrationPlanner.Config config;
  private final Predicate<String> grantsOptimize;
  private final Function<Mi.Group, Optional<String>> storeGroupId;

  private AccessReport(
      final Snapshot snapshot,
      final Plan plan,
      final MigrationPlanner.Config config,
      final Predicate<String> grantsOptimize,
      final Function<Mi.Group, Optional<String>> storeGroupId) {
    this.snapshot = snapshot;
    this.plan = plan;
    this.config = config;
    this.grantsOptimize = grantsOptimize;
    this.storeGroupId = storeGroupId;
  }

  /**
   * @param grantsOptimize whether the MI role of that name has {@code write:*} on Optimize
   * @param userId the store id of an MI user, empty when it is not migrated
   * @param clientId the store id of an MI client
   * @param storeGroupId the store id of an MI group the plan knows, empty otherwise
   * @param mappingRuleId the store id of an MI mapping rule, empty when it is not migrated
   */
  static List<PrincipalAccess> of(
      final Snapshot snapshot,
      final Plan plan,
      final MigrationPlanner.Config config,
      final Predicate<String> grantsOptimize,
      final Function<Mi.User, Optional<String>> userId,
      final Function<String, Optional<String>> clientId,
      final Function<Mi.Group, Optional<String>> storeGroupId,
      final Function<Mi.MappingRule, Optional<String>> mappingRuleId) {
    final AccessReport report =
        new AccessReport(snapshot, plan, config, grantsOptimize, storeGroupId);
    final List<PrincipalAccess> access = new ArrayList<>();
    snapshot.users().forEach(user -> access.add(report.user(user, userId.apply(user.user()))));
    snapshot
        .clients()
        .forEach(
            client ->
                access.add(report.client(client, clientId.apply(client.client().clientId()))));
    final Map<String, List<Mi.MappingRule>> rulesByClaim = new LinkedHashMap<>();
    snapshot
        .mappingRules()
        .forEach(
            rule ->
                rulesByClaim
                    .computeIfAbsent(
                        rule.claimName() + "=" + rule.claimValue(), claim -> new ArrayList<>())
                    .add(rule));
    rulesByClaim.forEach(
        (claim, rules) ->
            access.add(
                report.mappingRule(
                    claim,
                    rules,
                    rules.stream().map(mappingRuleId).flatMap(Optional::stream).findFirst())));
    return List.copyOf(access);
  }

  private PrincipalAccess user(final Mi.UserWithRoles withRoles, final Optional<String> storeId) {
    final Mi.User user = withRoles.user();
    final List<Mi.GroupWithRolesAndUsers> groups =
        snapshot.groups().stream()
            .filter(group -> group.users().stream().anyMatch(u -> u.id().equals(user.id())))
            .toList();
    final List<Mi.Role> roles = new ArrayList<>(withRoles.roles());
    groups.forEach(group -> roles.addAll(group.roles()));
    final Set<String> tenants = new TreeSet<>();
    for (final var tenant : snapshot.tenants()) {
      final boolean direct = tenant.users().stream().anyMatch(u -> u.id().equals(user.id()));
      final boolean viaGroup =
          tenant.groups().stream()
              .anyMatch(g -> groups.stream().anyMatch(own -> own.group().id().equals(g.id())));
      if (direct || viaGroup) {
        tenants.add(tenant.tenant().tenantId());
      }
    }
    final Access before = new Access(componentsOf(roles, everyoneHasOptimize()), tenants);
    final Access after =
        storeId
            .map(
                id -> {
                  final Set<String> groupIds = new HashSet<>();
                  if (config.groupsClaimConfigured()) {
                    groups.forEach(
                        group -> storeGroupId.apply(group.group()).ifPresent(groupIds::add));
                  } else {
                    groupIds.addAll(parentsOf(ParentKind.GROUP, EntityType.USER, id));
                  }
                  return storeAccess(EntityType.USER, id, groupIds);
                })
            .orElse(Access.NONE);
    final String name = user.username() != null ? user.username() : user.id();
    return new PrincipalAccess(EntityType.USER, name, storeId.orElse(null), before, after);
  }

  private PrincipalAccess client(
      final Mi.ClientWithPermissions withPermissions, final Optional<String> storeId) {
    final boolean access =
        withPermissions.permissions() != null
            && withPermissions.permissions().stream()
                .anyMatch(
                    p ->
                        "write:*".equals(p.definition())
                            && config.audience().equals(p.resourceServerAudience()));
    final Access before =
        access ? new Access(Set.of(OPTIMIZE_COMPONENT), Set.of(ALL_TENANTS)) : Access.NONE;
    final Access after =
        storeId.map(id -> storeAccess(EntityType.CLIENT, id, Set.of())).orElse(Access.NONE);
    final String name = withPermissions.client().clientId();
    return new PrincipalAccess(EntityType.CLIENT, name, storeId.orElse(null), before, after);
  }

  /**
   * The rules on one claim value apply together to a token, in MI as in the store where the planner
   * merges them, so they are reported as one principal.
   */
  private PrincipalAccess mappingRule(
      final String claim, final List<Mi.MappingRule> rules, final Optional<String> storeId) {
    final List<Mi.Role> roles = new ArrayList<>();
    final Set<String> tenants = new TreeSet<>();
    rules.stream()
        .filter(config::miMatches)
        .forEach(
            rule -> {
              if (rule.appliedRoles() != null) {
                roles.addAll(rule.appliedRoles());
              }
              if (rule.appliedTenants() != null) {
                rule.appliedTenants().forEach(tenant -> tenants.add(tenant.tenantId()));
              }
            });
    final Access before = new Access(componentsOf(roles, false), tenants);
    final Access after =
        storeId.map(id -> storeAccess(EntityType.MAPPING_RULE, id, Set.of())).orElse(Access.NONE);
    return new PrincipalAccess(EntityType.MAPPING_RULE, claim, storeId.orElse(null), before, after);
  }

  private Set<String> componentsOf(final Collection<Mi.Role> roles, final boolean everyone) {
    final Set<String> components = new TreeSet<>();
    if (everyone || roles.stream().anyMatch(role -> grantsOptimize.test(role.name()))) {
      components.add(OPTIMIZE_COMPONENT);
    }
    if (roles.stream().anyMatch(role -> config.adminRoles().contains(role.name()))) {
      components.add(OPTIMIZE_ADMIN_COMPONENT);
    }
    return components;
  }

  /** MI gives its default user role to every user, also to users it has no other role for. */
  private boolean everyoneHasOptimize() {
    return snapshot.mode() == Mi.Mode.KEYCLOAK
        && snapshot.roles().stream()
            .anyMatch(
                role ->
                    "Default user role".equals(role.role().name())
                        && grantsOptimize.test(role.role().name()));
  }

  private Access storeAccess(
      final EntityType type, final String id, final Collection<String> groupIds) {
    final Set<String> roleIds = new HashSet<>(parentsOf(ParentKind.ROLE, type, id));
    groupIds.forEach(
        groupId -> roleIds.addAll(parentsOf(ParentKind.ROLE, EntityType.GROUP, groupId)));

    final Set<String> components =
        new TreeSet<>(grantsOf(AuthorizationOwnerType.valueOf(type.name()), id));
    groupIds.forEach(groupId -> components.addAll(grantsOf(AuthorizationOwnerType.GROUP, groupId)));
    roleIds.forEach(roleId -> components.addAll(grantsOf(AuthorizationOwnerType.ROLE, roleId)));

    final Set<String> tenants = new TreeSet<>(parentsOf(ParentKind.TENANT, type, id));
    groupIds.forEach(
        groupId -> tenants.addAll(parentsOf(ParentKind.TENANT, EntityType.GROUP, groupId)));
    roleIds.forEach(
        roleId -> tenants.addAll(parentsOf(ParentKind.TENANT, EntityType.ROLE, roleId)));
    return new Access(components, tenants);
  }

  private Set<String> parentsOf(final ParentKind kind, final EntityType type, final String id) {
    final Set<String> parents = new HashSet<>();
    for (final Member member : plan.members()) {
      if (member.parentKind() == kind && member.type() == type && member.memberId().equals(id)) {
        parents.add(member.parentId());
      }
    }
    return parents;
  }

  private Set<String> grantsOf(final AuthorizationOwnerType ownerType, final String ownerId) {
    final Set<String> components = new HashSet<>();
    plan.authorizations()
        .values()
        .forEach(
            grant -> {
              if (grant.ownerType() == ownerType && grant.ownerId().equals(ownerId)) {
                components.add(grant.resourceId());
              }
            });
    return components;
  }

  /** The Optimize components and tenants a principal has. */
  record Access(Set<String> components, Set<String> tenants) {
    static final Access NONE = new Access(Set.of(), Set.of());

    Access {
      components = Set.copyOf(components);
      tenants = Set.copyOf(tenants);
    }

    @Override
    public String toString() {
      return "components " + new TreeSet<>(components) + ", tenants " + new TreeSet<>(tenants);
    }
  }

  /**
   * @param storeId the id the principal has in the store, null when it is not migrated
   */
  record PrincipalAccess(
      EntityType type, String name, String storeId, Access before, Access after) {

    boolean changed() {
      return !before.equals(after);
    }

    @Override
    public String toString() {
      return "%s '%s'%s: before %s; after %s"
          .formatted(
              type,
              name,
              storeId == null ? " (not migrated)" : storeId.equals(name) ? "" : " as " + storeId,
              before,
              after);
    }
  }
}
