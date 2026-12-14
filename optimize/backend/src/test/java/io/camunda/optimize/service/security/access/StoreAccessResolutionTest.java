/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryAuthorizations;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryGroups;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryMappingRules;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryRoles;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryTenants;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.authz.AuthorizationChecker;
import io.camunda.security.core.authz.AuthorizationService;
import io.camunda.security.core.authz.LazyTokenClaimsConverter;
import io.camunda.security.core.authz.PropertyAuthorizationEvaluatorRegistry;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Resolves grants through CSL's own claim converter and checker, wired to the store adapters. */
class StoreAccessResolutionTest {

  private static final String OPTIMIZE = "optimize";
  private static final String OPTIMIZE_ADMIN = "optimize-admin";

  private static final RequiredAuthorization<Void> OPTIMIZE_ACCESS =
      RequiredAuthorization.<Void>of(
              builder ->
                  builder
                      .resourceType(AuthorizationResourceType.COMPONENT)
                      .permissionType(PermissionType.ACCESS))
          .withResourceId(OPTIMIZE);

  private final InMemoryRoles roles = new InMemoryRoles();
  private final InMemoryGroups groups = new InMemoryGroups();
  private final InMemoryMappingRules mappingRules = new InMemoryMappingRules();
  private final InMemoryTenants tenants = new InMemoryTenants();
  private final InMemoryAuthorizations authorizations = new InMemoryAuthorizations();

  @Test
  void shouldResolveAGrantOnTheUser() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE);

    // when / then
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "demo"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "other"), OPTIMIZE)).isEmpty();
  }

  @Test
  void shouldResolveAGrantOnTheClient() {
    // given
    grant(AuthorizationOwnerType.CLIENT, "reporting", OPTIMIZE);

    // when / then
    assertThat(permissions(withGroupsClaim(), Map.of("client_id", "reporting"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
  }

  @Test
  void shouldResolveAGrantOnAGroupFromTheToken() {
    // given
    grant(AuthorizationOwnerType.GROUP, "finance", OPTIMIZE);

    // when / then
    assertThat(
            permissions(
                withGroupsClaim(), Map.of("sub", "demo", "groups", List.of("finance")), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
  }

  @Test
  void shouldIgnoreTokenGroupsWithoutAGroupsClaimConfigured() {
    // given
    grant(AuthorizationOwnerType.GROUP, "finance", OPTIMIZE);

    // when / then
    assertThat(
            permissions(
                new CamundaSecurityLibraryProperties(),
                Map.of("sub", "demo", "groups", List.of("finance")),
                OPTIMIZE))
        .isEmpty();
  }

  @Test
  void shouldResolveAGrantOnAStoredGroupWithoutAGroupsClaimConfigured() {
    // given a stored group with a user and a mapping rule as members
    groups.upsert(new GroupDto("finance", "Finance", null));
    groups.addMember("finance", new GroupMemberDto(EntityType.USER, "demo"));
    groups.addMember("finance", new GroupMemberDto(EntityType.MAPPING_RULE, "finance-team"));
    mappingRules.upsert(new MappingRuleDto("finance-team", "department", "finance", "Finance"));
    grant(AuthorizationOwnerType.GROUP, "finance", OPTIMIZE);
    final var withoutGroupsClaim = new CamundaSecurityLibraryProperties();

    // when / then the grant reaches the member user and the members of the mapping rule
    assertThat(permissions(withoutGroupsClaim, Map.of("sub", "demo"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(
            permissions(
                withoutGroupsClaim, Map.of("sub", "other", "department", "finance"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(permissions(withoutGroupsClaim, Map.of("sub", "other"), OPTIMIZE)).isEmpty();
  }

  @Test
  void shouldIgnoreStoredGroupsWithAGroupsClaimConfigured() {
    // given
    groups.upsert(new GroupDto("finance", "Finance", null));
    groups.addMember("finance", new GroupMemberDto(EntityType.USER, "demo"));
    grant(AuthorizationOwnerType.GROUP, "finance", OPTIMIZE);

    // when / then the token is the only source of groups
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "demo"), OPTIMIZE)).isEmpty();
  }

  @Test
  void shouldResolveAGrantOnARoleOfAStoredGroup() {
    // given
    groups.upsert(new GroupDto("finance", "Finance", null));
    groups.addMember("finance", new GroupMemberDto(EntityType.USER, "demo"));
    roles.upsert(new RoleDto("analysts", "Analysts", null));
    roles.addMember("analysts", new RoleMemberDto(EntityType.GROUP, "finance"));
    grant(AuthorizationOwnerType.ROLE, "analysts", OPTIMIZE);

    // when / then
    assertThat(permissions(new CamundaSecurityLibraryProperties(), Map.of("sub", "demo"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
  }

  @Test
  void shouldResolveAGrantOnAMappingRuleTheTokenMatches() {
    // given
    mappingRules.upsert(new MappingRuleDto("finance-team", "department", "finance", "Finance"));
    grant(AuthorizationOwnerType.MAPPING_RULE, "finance-team", OPTIMIZE);

    // when / then
    assertThat(
            permissions(
                withGroupsClaim(), Map.of("sub", "demo", "department", "finance"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(
            permissions(withGroupsClaim(), Map.of("sub", "demo", "department", "sales"), OPTIMIZE))
        .isEmpty();
  }

  @Test
  void shouldResolveAGrantOnARoleOfTheUserItsGroupsOrItsMappingRules() {
    // given
    roles.upsert(new RoleDto("analysts", "Analysts", null));
    roles.addMember("analysts", new RoleMemberDto(EntityType.USER, "demo"));
    roles.addMember("analysts", new RoleMemberDto(EntityType.GROUP, "finance"));
    roles.addMember("analysts", new RoleMemberDto(EntityType.MAPPING_RULE, "sales-team"));
    mappingRules.upsert(new MappingRuleDto("sales-team", "department", "sales", "Sales"));
    grant(AuthorizationOwnerType.ROLE, "analysts", OPTIMIZE);

    // when / then
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "demo"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(
            permissions(
                withGroupsClaim(), Map.of("sub", "other", "groups", List.of("finance")), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(
            permissions(withGroupsClaim(), Map.of("sub", "other", "department", "sales"), OPTIMIZE))
        .containsExactly(PermissionType.ACCESS);
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "other"), OPTIMIZE)).isEmpty();
  }

  @Test
  void shouldResolveTheTenantsOfTheUserItsGroupsItsRolesAndItsMappingRules() {
    // given
    roles.upsert(new RoleDto("analysts", "Analysts", null));
    roles.addMember("analysts", new RoleMemberDto(EntityType.USER, "demo"));
    mappingRules.upsert(new MappingRuleDto("sales-team", "department", "sales", "Sales"));
    addTenantMember("of-user", EntityType.USER, "demo");
    addTenantMember("of-group", EntityType.GROUP, "finance");
    addTenantMember("of-role", EntityType.ROLE, "analysts");
    addTenantMember("of-mapping-rule", EntityType.MAPPING_RULE, "sales-team");
    addTenantMember("of-someone-else", EntityType.USER, "other");

    // when
    final var authentication =
        authenticate(
            withGroupsClaim(),
            Map.of("sub", "demo", "groups", List.of("finance"), "department", "sales"));

    // then
    assertThat(authentication.authenticatedTenantIds())
        .containsExactlyInAnyOrder("of-user", "of-group", "of-role", "of-mapping-rule");
  }

  @Test
  void shouldResolveOnlyTheGrantedComponentUnlessGrantedOnEvery() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE);
    grant(AuthorizationOwnerType.USER, "admin", "*");

    // when / then
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "demo"), OPTIMIZE_ADMIN)).isEmpty();
    assertThat(permissions(withGroupsClaim(), Map.of("sub", "admin"), OPTIMIZE_ADMIN))
        .containsExactly(PermissionType.ACCESS);
  }

  @Test
  void shouldLetInAUserGrantedOptimizeOrEveryComponent() {
    // given
    grant(AuthorizationOwnerType.USER, "analyst", OPTIMIZE);
    grant(AuthorizationOwnerType.USER, "superuser", "*");
    roles.upsert(new RoleDto("analysts", "Analysts", null));
    roles.addMember("analysts", new RoleMemberDto(EntityType.USER, "member"));
    grant(AuthorizationOwnerType.ROLE, "analysts", OPTIMIZE);

    // when / then
    assertThat(mayEnter("analyst", true)).isTrue();
    assertThat(mayEnter("superuser", true)).isTrue();
    assertThat(mayEnter("member", true)).isTrue();
  }

  @Test
  void shouldKeepOutAUserWithoutAGrantOnOptimize() {
    // given optimize-admin alone does not let in: an admin needs optimize as well
    grant(AuthorizationOwnerType.USER, "admin", OPTIMIZE_ADMIN);
    grant(AuthorizationOwnerType.USER, "demo", "operate");

    // when / then
    assertThat(mayEnter("admin", true)).isFalse();
    assertThat(mayEnter("demo", true)).isFalse();
    assertThat(mayEnter("other", true)).isFalse();
  }

  @Test
  void shouldLetInEveryUserWithAuthorizationsDisabled() {
    // when / then, as CSL's AuthorizationService does in the Orchestration Cluster
    assertThat(mayEnter("other", false)).isTrue();
  }

  private boolean mayEnter(final String username, final boolean authorizationsEnabled) {
    final var properties = withGroupsClaim();
    properties.getAuthorizations().setEnabled(authorizationsEnabled);
    final var converter =
        new LazyTokenClaimsConverter(
            "sub",
            "client_id",
            false,
            new StoreMembershipAdapter(mappingRules, groups, roles, tenants, properties));
    return new AuthorizationService(
            new AuthorizationChecker(new StoreAuthorizationScopeAdapter(authorizations)),
            new PropertyAuthorizationEvaluatorRegistry(List.of()),
            authorizationsEnabled,
            false,
            converter)
        .check(converter.convert(Map.of("sub", username)), OPTIMIZE_ACCESS)
        .isRight();
  }

  private void grant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String resourceId) {
    authorizations.upsert(
        CslAccessStoreInitializer.initializedAuthorization(
            ownerType,
            ownerId,
            AuthorizationResourceType.COMPONENT,
            resourceId,
            Set.of(PermissionType.ACCESS)));
  }

  private Set<PermissionType> permissions(
      final CamundaSecurityLibraryProperties properties,
      final Map<String, Object> claims,
      final String component) {
    return new AuthorizationChecker(new StoreAuthorizationScopeAdapter(authorizations))
        .collectPermissionTypes(
            component, AuthorizationResourceType.COMPONENT, authenticate(properties, claims));
  }

  private void addTenantMember(
      final String tenantId, final EntityType memberType, final String memberId) {
    tenants.upsert(new TenantDto(tenantId, tenantId, null));
    tenants.addMember(tenantId, new TenantMemberDto(memberType, memberId));
  }

  private CamundaAuthentication authenticate(
      final CamundaSecurityLibraryProperties properties, final Map<String, Object> claims) {
    final var membership =
        new StoreMembershipAdapter(mappingRules, groups, roles, tenants, properties);
    return new LazyTokenClaimsConverter("sub", "client_id", false, membership).convert(claims);
  }

  private static CamundaSecurityLibraryProperties withGroupsClaim() {
    final var properties = new CamundaSecurityLibraryProperties();
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    return properties;
  }
}
