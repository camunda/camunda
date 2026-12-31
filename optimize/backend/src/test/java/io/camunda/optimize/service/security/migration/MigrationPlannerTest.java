/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.security.migration.MiFixtures.AUDIENCE;
import static io.camunda.optimize.service.security.migration.MiFixtures.OPTIMIZE;
import static io.camunda.optimize.service.security.migration.MiFixtures.config;
import static io.camunda.optimize.service.security.migration.MiFixtures.snapshot;
import static io.camunda.optimize.service.security.migration.MiFixtures.writeAll;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.service.security.migration.Finding.Severity;
import io.camunda.optimize.service.security.migration.Plan.Member;
import io.camunda.optimize.service.security.migration.Plan.ParentKind;
import io.camunda.optimize.service.security.migration.mi.Mi.MappingRule;
import io.camunda.optimize.service.security.migration.mi.Mi.Mode;
import io.camunda.optimize.service.security.migration.mi.Mi.Role;
import io.camunda.optimize.service.security.migration.mi.Mi.RoleWithPermissions;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.optimize.service.security.migration.mi.Mi.Tenant;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MigrationPlannerTest {

  @Test
  void shouldGiveAnOptimizeRoleItsDirectUsersAndAnAccessGrant() {
    // given
    final var config = config("preferred_username", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.roles()).containsKey("Optimize");
    assertThat(plan.members())
        .contains(new Member(ParentKind.ROLE, "Optimize", EntityType.USER, "alice"));
    assertThat(plan.authorizations().values())
        .anySatisfy(
            grant -> {
              assertThat(grant.ownerType()).isEqualTo(AuthorizationOwnerType.ROLE);
              assertThat(grant.ownerId()).isEqualTo("Optimize");
              assertThat(grant.resourceId()).isEqualTo("optimize");
            });
  }

  @Test
  void shouldGiveNoAccessToAUserWithOnlyAnOperateRole() {
    // given
    final var config = config("preferred_username", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.members()).noneMatch(member -> member.memberId().equals("bob"));
    assertThat(plan.roles()).doesNotContainKey("Operate");
  }

  @Test
  void shouldPutMembersOfAConfiguredAdminRoleInTheAdminRole() {
    // given
    final var config = config("preferred_username", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.members())
        .contains(new Member(ParentKind.ROLE, "admin", EntityType.USER, "carol"));
    assertThat(plan.authorizations().values())
        .filteredOn(grant -> grant.ownerId().equals("admin"))
        .extracting(grant -> grant.resourceId())
        .containsExactlyInAnyOrder("optimize", "optimize-admin");
    assertThat(plan.hasBlocker()).isFalse();
  }

  @Test
  void shouldMigrateAGroupWithItsUsersWhenGroupsAreNotInTheToken() {
    // given
    final var config = config("preferred_username", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.groups()).containsKey("analysts");
    assertThat(plan.members())
        .contains(
            new Member(ParentKind.GROUP, "analysts", EntityType.USER, "erin"),
            new Member(ParentKind.ROLE, "Optimize", EntityType.GROUP, "analysts"));
  }

  @Test
  void shouldSkipAUserWithoutTheConfiguredClaimValueAndWarn() {
    // given
    final var config = config("email", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.members()).noneMatch(member -> member.memberId().equals("erin"));
    assertThat(plan.members())
        .contains(new Member(ParentKind.ROLE, "Optimize", EntityType.USER, "alice@corp.io"));
    assertThat(plan.findings())
        .anyMatch(f -> f.severity() == Severity.WARN && f.message().contains("erin"));
  }

  @Test
  void shouldGrantAClientWithDirectAccess() {
    // given
    final var config = config("preferred_username", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.authorizations().values())
        .filteredOn(grant -> grant.ownerType() == AuthorizationOwnerType.CLIENT)
        .extracting(grant -> grant.ownerId())
        .containsExactly("reporting");
    assertThat(plan.hasBlocker()).isFalse();
    assertThat(plan.findings()).noneMatch(f -> f.message().contains("no client id claim"));
  }

  @Test
  void shouldBlockWhenTheClientIdClaimIsUnset() {
    // given
    final var config = config("preferred_username", null);

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.findings())
        .anyMatch(f -> f.severity() == Severity.BLOCKER && f.message().contains("client-id-claim"));
  }

  @Test
  void shouldBlockWhenClientTokensWouldBeTakenForUsers() {
    // given
    final var base = config("preferred_username", "client_id");
    final var config =
        new MigrationPlanner.Config(
            base.audience(),
            base.usernameClaim(),
            base.clientIdClaim(),
            true,
            base.groupsClaimConfigured(),
            base.idPattern(),
            base.groupIdPattern(),
            base.adminRoles(),
            base.seedHasAdmin(),
            base.seeded());

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.findings())
        .anyMatch(
            f -> f.severity() == Severity.BLOCKER && f.message().contains("prefer-username-claim"));
  }

  @Test
  void shouldBlockWhenTheDefaultUserRoleIsAnAdminRole() {
    // given
    final var base = config("preferred_username", "client_id");
    final var config =
        withSeed(base, Set.of("Optimize Admins", "Default user role"), SeededAccess.none());

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.findings())
        .anyMatch(
            f -> f.severity() == Severity.BLOCKER && f.message().contains("Default user role"));
  }

  @Test
  void shouldWarnAndNotGrantEverybodyForTheDefaultUserRole() {
    // given
    final var base = snapshot();
    final var roles = new java.util.ArrayList<>(base.roles());
    roles.add(
        new RoleWithPermissions(new Role("Default user role", null), List.of(writeAll(AUDIENCE))));
    final var withDefaultRole =
        new Snapshot(
            base.mode(),
            roles,
            base.users(),
            base.groups(),
            base.clients(),
            base.mappingRules(),
            base.tenants());

    // when
    final Plan plan =
        MigrationPlanner.plan(withDefaultRole, config("preferred_username", "client_id"));

    // then
    assertThat(plan.roles().keySet()).noneMatch(id -> id.contains("Default"));
    assertThat(plan.findings())
        .anyMatch(f -> f.severity() == Severity.WARN && f.message().contains("Default user role"));
  }

  @Test
  void shouldMigrateValidTenantsWithMembersAndReportAnInvalidOne() {
    // given
    final var config = config("preferred_username", "client_id");

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config);

    // then
    assertThat(plan.tenants()).containsOnlyKeys("<default>", "tenant-a");
    assertThat(plan.members())
        .contains(
            new Member(ParentKind.TENANT, "tenant-a", EntityType.USER, "alice"),
            new Member(ParentKind.TENANT, "tenant-a", EntityType.GROUP, "analysts"),
            new Member(ParentKind.TENANT, "tenant-a", EntityType.CLIENT, "reporting"));
    assertThat(plan.findings())
        .anyMatch(f -> f.severity() == Severity.WARN && f.message().contains("longer-than-31"));
  }

  @Test
  void shouldBlockWhenNobodyWouldBeAdmin() {
    // given
    final var base = MiFixtures.config("preferred_username", "client_id");
    final var noAdminRoles =
        new MigrationPlanner.Config(
            base.audience(),
            base.usernameClaim(),
            base.clientIdClaim(),
            false,
            false,
            base.idPattern(),
            base.groupIdPattern(),
            Set.of(),
            false,
            SeededAccess.none());

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), noAdminRoles);

    // then
    assertThat(plan.hasBlocker()).isTrue();
  }

  @Test
  void shouldMigrateOnlyTheMappingRulesManagementIdentityMatches() {
    // given
    final var rules =
        List.of(
            new MappingRule(
                "analysts-rule", "groups", "g-1", "CONTAINS", "ROLE", Set.of(OPTIMIZE), Set.of()),
            new MappingRule(
                "sales-rule", "department", "sales", "EQUALS", "ROLE", Set.of(OPTIMIZE), Set.of()),
            new MappingRule(
                "list-equals-rule", "groups", "g-2", "EQUALS", "ROLE", Set.of(OPTIMIZE), Set.of()),
            new MappingRule(
                "partial-rule", "email", "corp", "CONTAINS", "ROLE", Set.of(OPTIMIZE), Set.of()));
    final var base = snapshot();
    final var oidc =
        new Snapshot(Mode.OIDC, base.roles(), List.of(), List.of(), List.of(), rules, List.of());

    // when
    final Plan plan = MigrationPlanner.plan(oidc, config("sub", "client_id"));

    // then
    assertThat(plan.mappingRules()).containsOnlyKeys("analysts-rule", "sales-rule");
    assertThat(plan.members())
        .contains(
            new Member(ParentKind.ROLE, "Optimize", EntityType.MAPPING_RULE, "analysts-rule"),
            new Member(ParentKind.ROLE, "Optimize", EntityType.MAPPING_RULE, "sales-rule"));
    assertThat(plan.findings())
        .filteredOn(f -> f.severity() == Severity.WARN)
        .anyMatch(f -> f.message().contains("list-equals-rule"))
        .anyMatch(f -> f.message().contains("partial-rule"));
    // and a rule Management Identity never matched had no access before either
    assertThat(access(plan, "groups=g-2").changed()).isFalse();
    assertThat(access(plan, "email=corp").changed()).isFalse();
  }

  @Test
  void shouldMigrateAContainsMappingRuleOnAConfiguredListClaim() {
    // given
    final var rules =
        List.of(
            new MappingRule(
                "partial-rule", "email", "corp", "CONTAINS", "ROLE", Set.of(OPTIMIZE), Set.of()));
    final var base = snapshot();
    final var oidc =
        new Snapshot(Mode.OIDC, base.roles(), List.of(), List.of(), List.of(), rules, List.of());
    final var defaults = config("sub", "client_id");
    final var config =
        new MigrationPlanner.Config(
            defaults.audience(),
            defaults.usernameClaim(),
            defaults.clientIdClaim(),
            defaults.preferUsernameClaim(),
            defaults.groupsClaimConfigured(),
            defaults.idPattern(),
            defaults.groupIdPattern(),
            defaults.adminRoles(),
            defaults.seedHasAdmin(),
            defaults.seeded(),
            Set.of("email"));

    // when
    final Plan plan = MigrationPlanner.plan(oidc, config);

    // then
    assertThat(plan.mappingRules()).containsOnlyKeys("partial-rule");
    assertThat(access(plan, "email=corp").changed()).isFalse();
  }

  @Test
  void shouldAcceptASeededRoleThatGrantsWhatTheMigratedRoleGrants() {
    // given
    final var seeded = new SeededAccess(Map.of("Optimize", Set.of("optimize")), Map.of(), Map.of());

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), seeded(seeded));

    // then
    assertThat(plan.hasBlocker()).isFalse();
  }

  @Test
  void shouldBlockWhenASeededRoleGrantsMoreThanTheMigratedRole() {
    // given
    final var seeded =
        new SeededAccess(
            Map.of("Optimize", Set.of("optimize", "optimize-admin")), Map.of(), Map.of());

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), seeded(seeded));

    // then
    assertThat(plan.findings())
        .anyMatch(
            f ->
                f.severity() == Severity.BLOCKER
                    && f.message().contains("role 'Optimize' is both seeded"));
  }

  @Test
  void shouldBlockWhenASeededGroupGrantsLessThanTheMigratedGroupGetsThroughItsRole() {
    // given the migrated group gets optimize through the Optimize role
    final var seeded = new SeededAccess(Map.of(), Map.of("analysts", Set.of()), Map.of());

    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), seeded(seeded));

    // then
    assertThat(plan.findings())
        .anyMatch(
            f ->
                f.severity() == Severity.BLOCKER
                    && f.message().contains("group 'analysts' is both seeded"));
  }

  @Test
  void shouldBlockWhenASeededMappingRuleMatchesAnotherClaim() {
    // given
    final var seeded =
        new SeededAccess(
            Map.of(),
            Map.of(),
            Map.of(
                "analysts-rule",
                new SeededAccess.SeededMappingRule("groups", "g-2", Set.of("optimize"))));

    // when
    final Plan plan = MigrationPlanner.plan(oidcWithMappingRule(), seeded(seeded));

    // then
    assertThat(plan.findings())
        .anyMatch(f -> f.severity() == Severity.BLOCKER && f.message().contains("'analysts-rule'"));
  }

  @Test
  void shouldAcceptASeededMappingRuleWithTheSameClaimAndAccess() {
    // given
    final var seeded =
        new SeededAccess(
            Map.of(),
            Map.of(),
            Map.of(
                "analysts-rule",
                new SeededAccess.SeededMappingRule("groups", "g-1", Set.of("optimize"))));

    // when
    final Plan plan = MigrationPlanner.plan(oidcWithMappingRule(), seeded(seeded));

    // then
    assertThat(plan.findings())
        .noneMatch(f -> f.severity() == Severity.BLOCKER && f.message().contains("analysts-rule"));
  }

  @Test
  void shouldReportTheAccessOfEachPrincipalBeforeAndAfter() {
    // when
    final Plan plan = MigrationPlanner.plan(snapshot(), config("preferred_username", "client_id"));

    // then a user keeps access through a group, an admin stays admin
    assertThat(access(plan, "erin").changed()).isFalse();
    assertThat(access(plan, "erin").after())
        .isEqualTo(new AccessReport.Access(Set.of("optimize"), Set.of("tenant-a")));
    assertThat(access(plan, "carol").after().components())
        .containsExactlyInAnyOrder("optimize", "optimize-admin");
    assertThat(access(plan, "carol").changed()).isFalse();
    // and a tenant the store cannot hold is reported as lost
    assertThat(access(plan, "alice").changed()).isTrue();
    assertThat(access(plan, "alice").after().tenants()).containsExactly("tenant-a");
    // and a client goes from every tenant to its own
    assertThat(access(plan, "reporting").before().tenants())
        .containsExactly(AccessReport.ALL_TENANTS);
    assertThat(access(plan, "reporting").after())
        .isEqualTo(new AccessReport.Access(Set.of("optimize"), Set.of("tenant-a")));
    // and principals without Optimize access stay without it
    assertThat(access(plan, "zeebe").changed()).isFalse();
    assertThat(access(plan, "bob").after()).isEqualTo(AccessReport.Access.NONE);
  }

  @Test
  void shouldReportTheRulesOnOneClaimValueTogetherAsTheyAreMerged() {
    // given
    final var rules =
        List.of(
            new MappingRule("ci-role", "azp", "ci", "EQUALS", "ROLE", Set.of(OPTIMIZE), Set.of()),
            new MappingRule(
                "ci-tenant",
                "azp",
                "ci",
                "EQUALS",
                "TENANT",
                Set.of(),
                Set.of(new Tenant("tenant-a", "Tenant A"))));
    final var base = snapshot();
    final var oidc =
        new Snapshot(
            Mode.OIDC, base.roles(), List.of(), List.of(), List.of(), rules, base.tenants());

    // when
    final Plan plan = MigrationPlanner.plan(oidc, config("sub", "client_id"));

    // then
    final var access = access(plan, "azp=ci");
    assertThat(access.before())
        .isEqualTo(new AccessReport.Access(Set.of("optimize"), Set.of("tenant-a")));
    assertThat(access.changed()).isFalse();
  }

  private static AccessReport.PrincipalAccess access(final Plan plan, final String name) {
    return plan.access().stream()
        .filter(access -> access.name().equals(name))
        .findFirst()
        .orElseThrow();
  }

  private static Snapshot oidcWithMappingRule() {
    final var base = snapshot();
    return new Snapshot(
        Mode.OIDC,
        base.roles(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new MappingRule(
                "analysts-rule", "groups", "g-1", "CONTAINS", "ROLE", Set.of(OPTIMIZE), Set.of())),
        List.of());
  }

  private static MigrationPlanner.Config seeded(final SeededAccess seeded) {
    final var base = config("preferred_username", "client_id");
    return withSeed(base, base.adminRoles(), seeded);
  }

  private static MigrationPlanner.Config withSeed(
      final MigrationPlanner.Config base, final Set<String> adminRoles, final SeededAccess seeded) {
    return new MigrationPlanner.Config(
        base.audience(),
        base.usernameClaim(),
        base.clientIdClaim(),
        false,
        base.groupsClaimConfigured(),
        base.idPattern(),
        base.groupIdPattern(),
        adminRoles,
        base.seedHasAdmin(),
        seeded);
  }
}
