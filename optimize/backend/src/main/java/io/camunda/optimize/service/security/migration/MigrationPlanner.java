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
import static io.camunda.optimize.service.security.migration.BuiltInAccess.ADMIN_ROLE_ID;
import static io.camunda.optimize.service.security.migration.BuiltInAccess.DEFAULT_TENANT_ID;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.service.security.migration.IdentifierMapper.IdKind;
import io.camunda.optimize.service.security.migration.Plan.ParentKind;
import io.camunda.optimize.service.security.migration.mi.Mi;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns a Management Identity snapshot into the access store content it implies. A pure function:
 * it reads no store and writes nothing, so it is tested with fixtures.
 *
 * <p>An MI role that carries {@code write:*} on the Optimize audience becomes a store role with an
 * {@code optimize} ACCESS grant, and its users, groups and mapping rules become its members.
 * Clients with {@code write:*} get the grant directly. Roles named in {@link Config#adminRoles()}
 * also put their members in the {@code admin} role.
 */
public final class MigrationPlanner {

  private static final String DEFAULT_USER_ROLE = "Default user role";
  private static final String WRITE_ALL = "write:*";
  private static final String EQUALS_OPERATOR = "EQUALS";
  private static final String CONTAINS_OPERATOR = "CONTAINS";
  static final Set<String> DEFAULT_LIST_CLAIMS = Set.of("groups", "roles", "wids", "amr");
  private static final Pattern TENANT_ID = Pattern.compile("^[\\w.-]{1,31}$");

  private final Snapshot snapshot;
  private final Config config;
  private final PlanBuilder plan = new PlanBuilder();
  private final IdentifierMapper ids = new IdentifierMapper();
  private final PrincipalIds principals;
  private final Map<String, String> storeRoleIdByMiRoleName = new HashMap<>();
  private final Map<Mi.MappingRule, String> storeIdByMiMappingRule = new IdentityHashMap<>();
  private boolean adminHasMembers;

  private MigrationPlanner(final Snapshot snapshot, final Config config) {
    this.snapshot = snapshot;
    this.config = config;
    principals = new PrincipalIds(config, ids, plan, snapshot.groups());
    ids.reserve(IdKind.ROLE, ADMIN_ROLE_ID);
  }

  public static Plan plan(final Snapshot snapshot, final Config config) {
    return new MigrationPlanner(snapshot, config).plan();
  }

  private Plan plan() {
    planSettings();
    planRoles();
    planTenants();
    planUserRoleMembers();
    planGroupRoleMembers();
    planClients();
    planMappingRules();
    planAdmin();
    checkSeedCollisions(plan.build());
    reportAccess(plan.build());
    return plan.build();
  }

  /**
   * Optimize refuses to start in store mode without a client id claim, so a migration planned
   * without one would map clients for a configuration that cannot run.
   */
  private void planSettings() {
    if (config.clientIdClaim() == null) {
      plan.blocker(
          "camunda.security.authentication.oidc.client-id-claim is not set for the upgrade. Give"
              + " the upgrade the same camunda.security settings as Optimize; Optimize does not"
              + " start in store mode without it.");
    }
    if (config.preferUsernameClaim() && !snapshot.clients().isEmpty()) {
      plan.blocker(
          "camunda.security.authentication.oidc.prefer-username-claim is true, so Optimize takes"
              + " a client token that also has the username claim (Keycloak puts"
              + " preferred_username=service-account-<client> in every client token) for a user."
              + " The %d migrated clients would lose their access. Set it to false.",
          snapshot.clients().size());
    }
    if (config.adminRoles().contains(DEFAULT_USER_ROLE)) {
      plan.blocker(
          "'%s' is configured as an admin role, but MI gives it to every user, so everybody would"
              + " become an Optimize admin. Remove it from the admin roles.",
          DEFAULT_USER_ROLE);
    }
  }

  private void planRoles() {
    int ignored = 0;
    for (final var withPermissions : snapshot.roles()) {
      final Mi.Role role = withPermissions.role();
      if (!grantsOptimizeAccess(withPermissions.permissions())) {
        ignored++;
      } else if (DEFAULT_USER_ROLE.equals(role.name())) {
        plan.warn(
            "MI role '%s' applies to every user and carries write:* on Optimize; the store has no"
                + " equivalent of a role for everybody, so it is not migrated. Grant a group or"
                + " role in the store instead.",
            role.name());
      } else {
        planRole(role);
      }
    }
    if (ignored > 0) {
      plan.info("%d MI roles without write:* on Optimize were ignored.", ignored);
    }
  }

  private void planRole(final Mi.Role role) {
    final Optional<String> id = ids.map(IdKind.ROLE, config.idPattern(), role.name());
    if (id.isEmpty()) {
      plan.warn("MI role '%s' has no valid store id, skipped.", role.name());
      return;
    }
    final String roleId = id.get();
    plan.role(new RoleDto(roleId, role.name(), role.description()));
    plan.grantAccess(AuthorizationOwnerType.ROLE, roleId, OPTIMIZE_COMPONENT);
    storeRoleIdByMiRoleName.put(role.name(), roleId);
    if (!roleId.equals(role.name())) {
      plan.warn("MI role '%s' migrated as role '%s'.", role.name(), roleId);
    }
  }

  private void planTenants() {
    for (final var withMembers : snapshot.tenants()) {
      final String tenantId = withMembers.tenant().tenantId();
      if (!isValidTenantId(tenantId)) {
        plan.warn(
            "Tenant '%s' is not a valid store tenant id and is not migrated; %d users, %d groups"
                + " and %d applications lose access to it.",
            tenantId,
            withMembers.users().size(),
            withMembers.groups().size(),
            withMembers.applications().size());
        continue;
      }
      plan.tenant(new TenantDto(tenantId, withMembers.tenant().name(), null));
      addTenantMembers(tenantId, EntityType.USER, withMembers.users(), principals::user);
      addTenantMembers(tenantId, EntityType.GROUP, withMembers.groups(), principals::includeGroup);
      addTenantMembers(
          tenantId,
          EntityType.CLIENT,
          withMembers.applications(),
          client -> principals.client(client.clientId()));
    }
    plan.tenantIfAbsent(BuiltInAccess.defaultTenant());
  }

  private static boolean isValidTenantId(final String tenantId) {
    return DEFAULT_TENANT_ID.equals(tenantId) || TENANT_ID.matcher(tenantId).matches();
  }

  private <T> void addTenantMembers(
      final String tenantId,
      final EntityType memberType,
      final List<T> principalsOfTenant,
      final Function<T, Optional<String>> storeId) {
    principalsOfTenant.forEach(
        principal ->
            storeId
                .apply(principal)
                .ifPresent(id -> plan.member(ParentKind.TENANT, tenantId, memberType, id)));
  }

  private void planUserRoleMembers() {
    for (final var withRoles : snapshot.users()) {
      principals
          .user(withRoles.user())
          .ifPresent(userId -> addToRolesOf(withRoles.roles(), EntityType.USER, userId));
    }
  }

  /** Groups without a migrated or admin role are left out, unless a tenant has them. */
  private void planGroupRoleMembers() {
    for (final var withRoles : snapshot.groups()) {
      if (withRoles.roles().stream().anyMatch(role -> isMigratedOrAdminRole(role.name()))) {
        principals
            .includeGroup(withRoles.group())
            .ifPresent(groupId -> addToRolesOf(withRoles.roles(), EntityType.GROUP, groupId));
      }
    }
  }

  private void planClients() {
    boolean clientMigrated = false;
    for (final var withPermissions : snapshot.clients()) {
      if (grantsOptimizeAccess(withPermissions.permissions())) {
        clientMigrated |= planClient(withPermissions.client().clientId());
      }
    }
    if (clientMigrated) {
      plan.info(
          "In MI, clients see every tenant through the public API; in the store they see only the"
              + " tenants they are members of. The access report lists each client that loses"
              + " tenants.");
    }
  }

  private boolean planClient(final String clientId) {
    final Optional<String> id = principals.client(clientId);
    if (id.isEmpty()) {
      plan.warn("Client '%s' has no valid store id, skipped.", clientId);
      return false;
    }
    plan.grantAccess(AuthorizationOwnerType.CLIENT, id.get(), OPTIMIZE_COMPONENT);
    return true;
  }

  private void planMappingRules() {
    final Map<String, String> storeIdByClaim = new HashMap<>();
    for (final Mi.MappingRule rule : snapshot.mappingRules()) {
      if (!config.miMatches(rule)) {
        warnNotMigrated(rule);
        continue;
      }
      planMappingRule(rule, storeIdByClaim)
          .ifPresent(
              id -> {
                storeIdByMiMappingRule.put(rule, id);
                addMappingRuleMembers(rule, id);
              });
    }
  }

  /**
   * The store matches a rule both on a single-value claim and by membership in a list claim, so
   * migrating a rule that Management Identity never matched would grant new access.
   */
  private void warnNotMigrated(final Mi.MappingRule rule) {
    if (rule.operator() != null
        && !EQUALS_OPERATOR.equals(rule.operator())
        && !CONTAINS_OPERATOR.equals(rule.operator())) {
      plan.warn(
          "Mapping rule '%s' uses operator %s, which the store cannot express, so it is not"
              + " migrated.",
          rule.name(), rule.operator());
    } else if (config.listClaims().contains(rule.claimName())) {
      plan.warn(
          "Mapping rule '%s' compares the list claim '%s' with EQUALS, which Management Identity"
              + " never matches, so it is not migrated: the store would match it and grant new"
              + " access. Change it to CONTAINS before the upgrade if it should apply.",
          rule.name(), rule.claimName());
    } else {
      plan.warn(
          "Mapping rule '%s' uses CONTAINS on '%s', which is not a list claim, and Management"
              + " Identity only matches CONTAINS on a list claim, so it is not migrated. If '%s'"
              + " holds a list, add it to miMigration.listClaims.",
          rule.name(), rule.claimName(), rule.claimName());
    }
  }

  /** Rules matching the same claim value are one rule in the store, so they are merged. */
  private Optional<String> planMappingRule(
      final Mi.MappingRule rule, final Map<String, String> storeIdByClaim) {
    final String claim = rule.claimName() + "\u0000" + rule.claimValue();
    final String known = storeIdByClaim.get(claim);
    if (known != null) {
      plan.warn("Mapping rule '%s' duplicates another one, merged.", rule.name());
      return Optional.of(known);
    }
    final String original = rule.name() != null ? rule.name() : claim;
    final Optional<String> id = ids.map(IdKind.MAPPING_RULE, config.idPattern(), original);
    if (id.isEmpty()) {
      plan.warn("Mapping rule '%s' has no valid store id, skipped.", rule.name());
      return id;
    }
    storeIdByClaim.put(claim, id.get());
    plan.mappingRule(
        new MappingRuleDto(id.get(), rule.claimName(), rule.claimValue(), rule.name()));
    return id;
  }

  private void addMappingRuleMembers(final Mi.MappingRule rule, final String ruleId) {
    if (rule.appliedRoles() != null) {
      addToRolesOf(List.copyOf(rule.appliedRoles()), EntityType.MAPPING_RULE, ruleId);
    }
    if (rule.appliedTenants() != null) {
      rule.appliedTenants().stream()
          .map(Mi.Tenant::tenantId)
          .filter(plan::hasTenant)
          .forEach(
              tenantId ->
                  plan.member(ParentKind.TENANT, tenantId, EntityType.MAPPING_RULE, ruleId));
    }
  }

  private void planAdmin() {
    final Set<String> miRoleNames =
        snapshot.roles().stream().map(role -> role.role().name()).collect(Collectors.toSet());
    config.adminRoles().stream()
        .filter(name -> !miRoleNames.contains(name))
        .forEach(name -> plan.warn("Configured admin role '%s' does not exist in MI.", name));
    if (adminHasMembers) {
      plan.role(BuiltInAccess.adminRole());
      plan.grantAccess(AuthorizationOwnerType.ROLE, ADMIN_ROLE_ID, OPTIMIZE_COMPONENT);
      plan.grantAccess(AuthorizationOwnerType.ROLE, ADMIN_ROLE_ID, OPTIMIZE_ADMIN_COMPONENT);
    } else if (!config.seedHasAdmin()) {
      plan.blocker(
          "Nobody would hold optimize-admin: no member in the configured admin roles %s and no"
              + " admin in camunda.security.initialization.",
          config.adminRoles());
    }
  }

  /**
   * The seed runs on the first start after the upgrade and adds its members and grants to an entity
   * the migration created under the same id. That is only harmless when both sides grant the same.
   */
  private void checkSeedCollisions(final Plan draft) {
    final SeededAccess seeded = config.seeded();
    for (final String roleId : draft.roles().keySet()) {
      final Set<String> seededAccess = seeded.roles().get(roleId);
      final Set<String> migrated = grantsOf(draft, AuthorizationOwnerType.ROLE, roleId);
      if (seededAccess != null && !seededAccess.equals(migrated)) {
        blockCollision("role", roleId, seededAccess, migrated);
      }
    }
    for (final String groupId : draft.groups().keySet()) {
      final Set<String> seededAccess = seeded.groups().get(groupId);
      final Set<String> migrated = accessOf(draft, EntityType.GROUP, groupId);
      if (seededAccess != null && !seededAccess.equals(migrated)) {
        blockCollision("group", groupId, seededAccess, migrated);
      }
    }
    for (final MappingRuleDto rule : draft.mappingRules().values()) {
      final SeededAccess.SeededMappingRule seededRule =
          seeded.mappingRules().get(rule.mappingRuleId());
      if (seededRule == null) {
        continue;
      }
      if (!seededRule.claimName().equals(rule.claimName())
          || !seededRule.claimValue().equals(rule.claimValue())) {
        plan.blocker(
            "Mapping rule '%s' is seeded with claim %s=%s, but MI's rule of that id matches %s=%s;"
                + " the seeded claim would win and change who gets MI's access. Rename one of them.",
            rule.mappingRuleId(),
            seededRule.claimName(),
            seededRule.claimValue(),
            rule.claimName(),
            rule.claimValue());
        continue;
      }
      final Set<String> migrated = accessOf(draft, EntityType.MAPPING_RULE, rule.mappingRuleId());
      if (!seededRule.access().equals(migrated)) {
        blockCollision("mapping rule", rule.mappingRuleId(), seededRule.access(), migrated);
      }
    }
  }

  private void blockCollision(
      final String kind, final String id, final Set<String> seeded, final Set<String> migrated) {
    plan.blocker(
        "The %s '%s' is both seeded by camunda.security.initialization (grants %s) and migrated"
            + " from MI (grants %s); the seed would merge their members and grants. Rename one of"
            + " them or give both the same grants.",
        kind, id, new TreeSet<>(seeded), new TreeSet<>(migrated));
  }

  /** The components a group or mapping rule gets, directly or through the roles it is in. */
  private static Set<String> accessOf(
      final Plan draft, final EntityType memberType, final String memberId) {
    final AuthorizationOwnerType ownerType = AuthorizationOwnerType.valueOf(memberType.name());
    final Set<String> access = new HashSet<>(grantsOf(draft, ownerType, memberId));
    draft.members().stream()
        .filter(
            member ->
                member.parentKind() == ParentKind.ROLE
                    && member.type() == memberType
                    && member.memberId().equals(memberId))
        .forEach(
            member ->
                access.addAll(grantsOf(draft, AuthorizationOwnerType.ROLE, member.parentId())));
    return access;
  }

  private static Set<String> grantsOf(
      final Plan draft, final AuthorizationOwnerType ownerType, final String ownerId) {
    return draft.authorizations().values().stream()
        .filter(grant -> grant.ownerType() == ownerType && grant.ownerId().equals(ownerId))
        .map(grant -> grant.resourceId())
        .collect(Collectors.toSet());
  }

  private void reportAccess(final Plan draft) {
    final Set<String> optimizeRoles =
        snapshot.roles().stream()
            .filter(role -> grantsOptimizeAccess(role.permissions()))
            .map(role -> role.role().name())
            .collect(Collectors.toSet());
    plan.access(
        AccessReport.of(
            snapshot,
            draft,
            config,
            optimizeRoles::contains,
            principals::user,
            principals::client,
            principals::knownGroup,
            rule -> Optional.ofNullable(storeIdByMiMappingRule.get(rule))));
  }

  /** Adds the member to the store role of each migrated MI role, and to admin for admin roles. */
  private void addToRolesOf(
      final List<Mi.Role> miRoles, final EntityType memberType, final String memberId) {
    for (final Mi.Role role : miRoles) {
      final String storeRoleId = storeRoleIdByMiRoleName.get(role.name());
      if (storeRoleId != null) {
        plan.member(ParentKind.ROLE, storeRoleId, memberType, memberId);
      }
      if (config.adminRoles().contains(role.name())) {
        plan.member(ParentKind.ROLE, ADMIN_ROLE_ID, memberType, memberId);
        adminHasMembers = true;
      }
    }
  }

  private boolean isMigratedOrAdminRole(final String miRoleName) {
    return storeRoleIdByMiRoleName.containsKey(miRoleName)
        || config.adminRoles().contains(miRoleName);
  }

  private boolean grantsOptimizeAccess(final List<Mi.Permission> permissions) {
    return permissions != null
        && permissions.stream()
            .anyMatch(
                permission ->
                    WRITE_ALL.equals(permission.definition())
                        && config.audience().equals(permission.resourceServerAudience()));
  }

  /**
   * @param audience the resource server audience whose {@code write:*} means Optimize access
   * @param usernameClaim the CSL claim the store principal of a user is read from
   * @param clientIdClaim the CSL claim for clients, or null when unset
   * @param groupsClaimConfigured whether groups come from the token, so they are not stored
   * @param seedHasAdmin whether the seed configuration already provides an admin
   * @param seeded what the seed adds on the first start after the upgrade
   * @param listClaims the token claims that hold a list rather than a single value
   */
  public record Config(
      String audience,
      String usernameClaim,
      String clientIdClaim,
      boolean preferUsernameClaim,
      boolean groupsClaimConfigured,
      Pattern idPattern,
      Pattern groupIdPattern,
      Set<String> adminRoles,
      boolean seedHasAdmin,
      SeededAccess seeded,
      Set<String> listClaims) {

    public Config(
        final String audience,
        final String usernameClaim,
        final String clientIdClaim,
        final boolean preferUsernameClaim,
        final boolean groupsClaimConfigured,
        final Pattern idPattern,
        final Pattern groupIdPattern,
        final Set<String> adminRoles,
        final boolean seedHasAdmin,
        final SeededAccess seeded) {
      this(
          audience,
          usernameClaim,
          clientIdClaim,
          preferUsernameClaim,
          groupsClaimConfigured,
          idPattern,
          groupIdPattern,
          adminRoles,
          seedHasAdmin,
          seeded,
          DEFAULT_LIST_CLAIMS);
    }

    /**
     * Management Identity reads the claim of an EQUALS rule as a string and of a CONTAINS rule as a
     * list, and a claim of the other shape never matches.
     */
    boolean miMatches(final Mi.MappingRule rule) {
      final boolean listClaim = listClaims.contains(rule.claimName());
      if (rule.operator() == null || EQUALS_OPERATOR.equals(rule.operator())) {
        return !listClaim;
      }
      return CONTAINS_OPERATOR.equals(rule.operator()) && listClaim;
    }
  }
}
