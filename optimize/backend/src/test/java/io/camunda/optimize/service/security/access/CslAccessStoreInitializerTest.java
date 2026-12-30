/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryAuthorizations;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryGroups;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryMappingRules;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryRoles;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryTenants;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.security.api.model.config.initialization.ConfiguredAuthorization;
import io.camunda.security.api.model.config.initialization.ConfiguredGroup;
import io.camunda.security.api.model.config.initialization.ConfiguredMappingRule;
import io.camunda.security.api.model.config.initialization.ConfiguredRole;
import io.camunda.security.api.model.config.initialization.ConfiguredTenant;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CslAccessStoreInitializerTest {

  private final InMemoryRoles roles = new InMemoryRoles();
  private final InMemoryGroups groups = new InMemoryGroups();
  private final InMemoryTenants tenants = new InMemoryTenants();
  private final InMemoryMappingRules mappingRules = new InMemoryMappingRules();
  private final InMemoryAuthorizations authorizations = new InMemoryAuthorizations();
  private CamundaSecurityLibraryProperties properties;

  @BeforeEach
  void setup() {
    properties = new CamundaSecurityLibraryProperties();
    // the defaults are immutable; Spring binds configured values through these setters
    properties.getInitialization().setMappingRules(new ArrayList<>());
    properties.getInitialization().setRoles(new ArrayList<>());
    properties.getInitialization().setGroups(new ArrayList<>());
    properties.getInitialization().setTenants(new ArrayList<>());
    properties.getInitialization().setAuthorizations(new ArrayList<>());
    properties.getInitialization().setDefaultRoles(new LinkedHashMap<>());
  }

  @Test
  void shouldCreateTheAdminRoleWithItsMembersAndOptimizeGrants() {
    // given
    adminMembers("users", List.of("demo"));
    adminMembers("mappingRules", List.of("admins-claim"));

    // when
    start();

    // then
    assertThat(roles.get("admin")).isPresent();
    assertThat(roles.getMembers("admin"))
        .containsExactlyInAnyOrder(
            new RoleMemberDto(EntityType.USER, "demo"),
            new RoleMemberDto(EntityType.MAPPING_RULE, "admins-claim"));
    assertThat(authorizations.getAll())
        .extracting(
            AuthorizationDto::ownerType, AuthorizationDto::ownerId, AuthorizationDto::resourceId)
        .containsExactlyInAnyOrder(
            tuple(AuthorizationOwnerType.ROLE, "admin", "optimize"),
            tuple(AuthorizationOwnerType.ROLE, "admin", "optimize-admin"));
  }

  @Test
  void shouldInitializeConfiguredMappingRulesRolesAndComponentGrantsOnly() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getMappingRules()
        .add(new ConfiguredMappingRule("finance", "department", "finance"));
    properties
        .getInitialization()
        .getRoles()
        .add(
            new ConfiguredRole(
                "analysts", "Analysts", null, List.of(), List.of(), List.of("finance"), List.of()));
    properties
        .getInitialization()
        .getAuthorizations()
        .addAll(
            List.of(
                ConfiguredAuthorization.idBased(
                    AuthorizationOwnerType.ROLE,
                    "analysts",
                    AuthorizationResourceType.COMPONENT,
                    "optimize",
                    Set.of(PermissionType.ACCESS)),
                ConfiguredAuthorization.wildcard(
                    AuthorizationOwnerType.ROLE,
                    "analysts",
                    AuthorizationResourceType.PROCESS_DEFINITION,
                    Set.of(PermissionType.READ_PROCESS_DEFINITION))));

    // when
    start();

    // then
    assertThat(mappingRules.get("finance"))
        .contains(new MappingRuleDto("finance", "department", "finance", "finance"));
    assertThat(roles.getMembers("analysts"))
        .containsExactly(new RoleMemberDto(EntityType.MAPPING_RULE, "finance"));
    assertThat(authorizations.getAll())
        .filteredOn(authorization -> authorization.ownerId().equals("analysts"))
        .singleElement()
        .satisfies(
            authorization -> {
              assertThat(authorization.resourceType())
                  .isEqualTo(AuthorizationResourceType.COMPONENT);
              assertThat(authorization.resourceId()).isEqualTo("optimize");
            });
  }

  @Test
  void shouldKeepWhatAnAdminChangedOnRestart() {
    // given
    adminMembers("users", List.of("demo"));
    start();
    roles.upsert(new RoleDto("admin", "Optimize admins", "renamed by an admin"));
    final AuthorizationDto adminGrant = grantOn("optimize-admin");
    authorizations.upsert(
        new AuthorizationDto(
            adminGrant.id(),
            adminGrant.ownerType(),
            adminGrant.ownerId(),
            adminGrant.resourceType(),
            adminGrant.resourceId(),
            Set.of(PermissionType.ACCESS, PermissionType.READ)));

    // when
    start();

    // then
    assertThat(roles.get("admin"))
        .contains(new RoleDto("admin", "Optimize admins", "renamed by an admin"));
    assertThat(authorizations.getAll()).hasSize(2);
    assertThat(grantOn("optimize-admin").permissionTypes())
        .containsExactlyInAnyOrder(PermissionType.ACCESS, PermissionType.READ);
  }

  @Test
  void shouldGiveEveryInstanceTheSameIdsForTheSameGrants() {
    // given two instances that both find an empty store
    adminMembers("users", List.of("demo"));
    final var otherInstanceAuthorizations = new InMemoryAuthorizations();

    // when
    start();
    new CslAccessStoreInitializer(
            properties,
            new InMemoryRoles(),
            new InMemoryGroups(),
            new InMemoryTenants(),
            new InMemoryMappingRules(),
            otherInstanceAuthorizations,
            new AccessStoreValidation(properties, roles, groups, mappingRules))
        .afterSingletonsInstantiated();

    // then their writes land on the same documents rather than duplicating the grants
    assertThat(authorizations.getAll())
        .extracting(AuthorizationDto::id)
        .hasSize(2)
        .containsExactlyInAnyOrderElementsOf(
            otherInstanceAuthorizations.getAll().stream().map(AuthorizationDto::id).toList());
  }

  @Test
  void shouldIdentifyInitializedGrantsByOwnerAndResource() {
    // given
    adminMembers("users", List.of("demo"));

    // when
    start();

    // then
    assertThat(authorizations.getAll())
        .extracting(AuthorizationDto::id)
        .containsExactlyInAnyOrder(
            adminRoleGrantId("optimize"), adminRoleGrantId("optimize-admin"));
  }

  @Test
  void shouldRestoreConfiguredMembersOnRestart() {
    // given
    adminMembers("users", List.of("demo"));
    start();
    roles.removeMember("admin", new RoleMemberDto(EntityType.USER, "demo"));

    // when
    start();

    // then the configuration stays the source of the bootstrap admins
    assertThat(roles.getMembers("admin"))
        .containsExactly(new RoleMemberDto(EntityType.USER, "demo"));
  }

  @Test
  void shouldFailWithoutAnAdmin() {
    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("camunda.security.initialization.defaultRoles.admin.users");
  }

  @Test
  void shouldFailWhenTheAdminRoleHasNoMembers() {
    // given
    adminMembers("users", List.of());

    // when / then
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
  }

  @Test
  void shouldRefuseOidcWithoutAudiences() {
    // given
    adminMembers("users", List.of("demo"));
    oidc(Set.of(), "client_id");

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("oidc.audiences is empty");
    assertThat(roles.get("admin")).isEmpty();
  }

  @Test
  void shouldRefuseOidcWithoutAClientIdClaim() {
    // given
    adminMembers("users", List.of("demo"));
    oidc(Set.of("optimize"), null);

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("oidc.client-id-claim is not set");
  }

  @Test
  void shouldStartWithOidcAudiencesAndAClientIdClaim() {
    // given
    adminMembers("users", List.of("demo"));
    oidc(Set.of("optimize"), "client_id");

    // when
    start();

    // then
    assertThat(roles.get("admin")).isPresent();
  }

  @Test
  void shouldStartWithAnAdminGrantedDirectlyToAUser() {
    // given an admin granted earlier, without any initialization config
    authorizations.upsert(
        new AuthorizationDto(
            "1",
            AuthorizationOwnerType.USER,
            "demo",
            AuthorizationResourceType.COMPONENT,
            "optimize-admin",
            Set.of(PermissionType.ACCESS)));
    authorizations.upsert(
        new AuthorizationDto(
            "2",
            AuthorizationOwnerType.USER,
            "demo",
            AuthorizationResourceType.COMPONENT,
            "optimize",
            Set.of(PermissionType.ACCESS)));

    // when / then
    start();
  }

  @Test
  void shouldStartWithAnAdminGrantedOnEveryComponent() {
    // given
    authorizations.upsert(
        new AuthorizationDto(
            "1",
            AuthorizationOwnerType.USER,
            "demo",
            AuthorizationResourceType.COMPONENT,
            "*",
            Set.of(PermissionType.ACCESS)));

    // when / then
    start();
  }

  @Test
  void shouldRejectAPropertyBasedComponentGrant() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getAuthorizations()
        .add(
            ConfiguredAuthorization.propertyBased(
                AuthorizationOwnerType.USER,
                "demo",
                AuthorizationResourceType.COMPONENT,
                "assignee",
                Set.of(PermissionType.ACCESS)));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("Property-based grant");
  }

  @Test
  void shouldRejectAnUnknownMemberKindForTheAdminRole() {
    // given
    adminMembers("people", List.of("demo"));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("people");
  }

  @ParameterizedTest
  @ValueSource(strings = {"mappingRules", "mappingrules", "mapping-rules", "mapping.rules"})
  void shouldAcceptTheAdminMappingRuleKeysTheOrchestrationClusterAccepts(final String kind) {
    // given the key as written in YAML, or as Spring binds it from MAPPING_RULES
    properties
        .getInitialization()
        .getMappingRules()
        .add(new ConfiguredMappingRule("finance", "department", "finance"));
    adminMembers(kind, List.of("finance"));

    // when
    start();

    // then
    assertThat(roles.getMembers("admin"))
        .containsExactly(new RoleMemberDto(EntityType.MAPPING_RULE, "finance"));
  }

  @Test
  void shouldRejectAGrantWithoutAResourceId() {
    // given
    adminMembers("users", List.of("demo"));
    final var withoutResourceId = new ConfiguredAuthorization();
    withoutResourceId.setOwnerType(AuthorizationOwnerType.USER);
    withoutResourceId.setOwnerId("demo");
    withoutResourceId.setResourceType(AuthorizationResourceType.COMPONENT);
    withoutResourceId.setPermissions(Set.of("ACCESS"));
    properties.getInitialization().getAuthorizations().add(withoutResourceId);

    // when / then a missing id must not turn into a wildcard that also grants optimize-admin
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("without a resource id");
  }

  @Test
  void shouldInitializeConfiguredGroupsWithTheirMembersAndRoles() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getRoles()
        .add(
            new ConfiguredRole(
                "analysts", "Analysts", null, List.of(), List.of(), List.of(), List.of()));
    properties
        .getInitialization()
        .getGroups()
        .add(
            new ConfiguredGroup(
                "finance",
                "Finance",
                null,
                List.of("alice"),
                List.of("analysts"),
                List.of("finance-team"),
                List.of("reporting")));

    // when
    start();

    // then
    assertThat(groups.get("finance")).contains(new GroupDto("finance", "Finance", null));
    assertThat(groups.getMembers("finance"))
        .containsExactlyInAnyOrder(
            new GroupMemberDto(EntityType.USER, "alice"),
            new GroupMemberDto(EntityType.CLIENT, "reporting"),
            new GroupMemberDto(EntityType.MAPPING_RULE, "finance-team"));
    // the group joins the roles it lists, as the relation lives on the role side
    assertThat(roles.getMembers("analysts"))
        .containsExactly(new RoleMemberDto(EntityType.GROUP, "finance"));
  }

  @Test
  void shouldInitializeConfiguredTenantsWithTheirMembers() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getTenants()
        .add(
            new ConfiguredTenant(
                "finance",
                "Finance",
                null,
                List.of("alice"),
                List.of("reporting"),
                List.of("analysts"),
                List.of("finance-team"),
                List.of("finance-claim")));

    // when
    start();

    // then
    assertThat(tenants.get("finance")).contains(new TenantDto("finance", "Finance", null));
    assertThat(tenants.getMembers("finance"))
        .containsExactlyInAnyOrder(
            new TenantMemberDto(EntityType.USER, "alice"),
            new TenantMemberDto(EntityType.CLIENT, "reporting"),
            new TenantMemberDto(EntityType.ROLE, "analysts"),
            new TenantMemberDto(EntityType.GROUP, "finance-team"),
            new TenantMemberDto(EntityType.MAPPING_RULE, "finance-claim"));
  }

  @Test
  void shouldKeepATenantAndItsMembersAnAdminChanged() {
    // given a tenant that an admin renamed and emptied of one configured member
    adminMembers("users", List.of("demo"));
    tenants.insertIfAbsent(new TenantDto("finance", "Renamed", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.USER, "bob"));
    properties
        .getInitialization()
        .getTenants()
        .add(
            new ConfiguredTenant(
                "finance",
                "Finance",
                null,
                List.of("alice"),
                List.of(),
                List.of(),
                List.of(),
                List.of()));

    // when
    start();

    // then the rename stays and the configured member comes back
    assertThat(tenants.get("finance")).contains(new TenantDto("finance", "Renamed", null));
    assertThat(tenants.getMembers("finance"))
        .containsExactlyInAnyOrder(
            new TenantMemberDto(EntityType.USER, "bob"),
            new TenantMemberDto(EntityType.USER, "alice"));
  }

  @Test
  void shouldRejectATenantIdTheOrchestrationClusterRejectsBeforeWritingAnything() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getTenants()
        .add(
            new ConfiguredTenant(
                "finance analysts",
                "Analysts",
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of()));

    // when / then
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
    assertThat(tenants.getAll()).isEmpty();
    assertThat(roles.getAll()).isEmpty();
  }

  @Test
  void shouldFailWhenTheAdminGrantGoesToAnEmptyStoredGroup() {
    // given a stored group without members holding optimize-admin, and no groups claim
    groups.upsert(new GroupDto("admins", "Admins", null));
    authorizations.upsert(adminGrantOnGroup("admins"));
    authorizations.upsert(accessGrantOnGroup("admins"));

    // when / then nobody could administer Optimize
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
  }

  @Test
  void shouldStartWithAnAdminGrantOnATokenGroup() {
    // given group members come from the token, so Optimize cannot see them
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    authorizations.upsert(adminGrantOnGroup("admins"));
    authorizations.upsert(accessGrantOnGroup("admins"));

    // when / then
    start();
  }

  @Test
  void shouldStartWhenTheAdminRoleHasATokenGroup() {
    // given group members come from the token, so Optimize cannot see them
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    adminMembers("groups", List.of("admins"));

    // when / then
    start();
  }

  @Test
  void shouldStartWhenTheAdminRoleHasAStoredGroupWithMembers() {
    // given
    groups.upsert(new GroupDto("admins", "Admins", null));
    groups.addMember("admins", new GroupMemberDto(EntityType.USER, "demo"));
    adminMembers("groups", List.of("admins"));

    // when / then
    start();
  }

  @Test
  void shouldFailWhenTheAdminGrantGoesToAMissingGroupWithAnOrphanedMember() {
    // given a member left behind by a deleted group, which access resolution never finds
    groups.addMember("admins", new GroupMemberDto(EntityType.USER, "demo"));
    authorizations.upsert(adminGrantOnGroup("admins"));
    authorizations.upsert(accessGrantOnGroup("admins"));

    // when / then
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
  }

  @Test
  void shouldFailWhenTheAdminGrantGoesToAMissingRoleWithAnOrphanedMember() {
    // given a member left behind by a deleted role, which access resolution never finds
    roles.addMember("former-admins", new RoleMemberDto(EntityType.USER, "demo"));
    authorizations.upsert(
        CslAccessStoreInitializer.initializedAuthorization(
            AuthorizationOwnerType.ROLE,
            "former-admins",
            AuthorizationResourceType.COMPONENT,
            "optimize-admin",
            Set.of(PermissionType.ACCESS)));

    // when / then
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
  }

  @Test
  void shouldFailWhenTheAdminGrantGoesToAMissingMappingRule() {
    // given
    authorizations.upsert(
        CslAccessStoreInitializer.initializedAuthorization(
            AuthorizationOwnerType.MAPPING_RULE,
            "deleted-rule",
            AuthorizationResourceType.COMPONENT,
            "optimize-admin",
            Set.of(PermissionType.ACCESS)));

    // when / then
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
  }

  @Test
  void shouldStartWhenTheAdminGroupHasAnExistingMappingRule() {
    // given
    mappingRules.upsert(new MappingRuleDto("finance", "department", "finance", "finance"));
    groups.upsert(new GroupDto("admins", "Admins", null));
    groups.addMember("admins", new GroupMemberDto(EntityType.MAPPING_RULE, "finance"));
    authorizations.upsert(adminGrantOnGroup("admins"));
    authorizations.upsert(accessGrantOnGroup("admins"));

    // when / then
    start();
  }

  @Test
  void shouldRejectAGroupThatListsAnUnknownRole() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getGroups()
        .add(
            new ConfiguredGroup(
                "finance", "Finance", null, List.of(), List.of("missing"), List.of(), List.of()));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("missing");
  }

  @Test
  void shouldRejectARoleIdTheOrchestrationClusterRejectsBeforeWritingAnything() {
    // given a colon, which the initialized grant ids rely on ids not containing
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getMappingRules()
        .add(new ConfiguredMappingRule("finance", "department", "finance"));
    properties
        .getInitialization()
        .getRoles()
        .add(
            new ConfiguredRole(
                "finance:analysts", "Analysts", null, List.of(), List.of(), List.of(), List.of()));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("illegal characters");
    assertThat(mappingRules.getAll()).isEmpty();
    assertThat(roles.getAll()).isEmpty();
    assertThat(authorizations.getAll()).isEmpty();
  }

  @Test
  void shouldRejectARoleMemberIdTheOrchestrationClusterRejects() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getRoles()
        .add(
            new ConfiguredRole(
                "analysts",
                "Analysts",
                null,
                List.of("jane doe"),
                List.of(),
                List.of(),
                List.of()));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("illegal characters");
  }

  @Test
  void shouldRejectAGroupIdTheOrchestrationClusterRejectsBeforeWritingAnything() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getGroups()
        .add(
            new ConfiguredGroup(
                "finance analysts", "Analysts", null, List.of(), List.of(), List.of(), List.of()));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("illegal characters");
    assertThat(groups.getAll()).isEmpty();
    assertThat(roles.getAll()).isEmpty();
  }

  @Test
  void shouldRejectAGroupMemberIdTheOrchestrationClusterRejects() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getGroups()
        .add(
            new ConfiguredGroup(
                "finance", "Finance", null, List.of("jane doe"), List.of(), List.of(), List.of()));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("illegal characters");
  }

  @Test
  void shouldAcceptAdminMemberIdsTheOrchestrationClusterAccepts() {
    // given an identity provider subject outside the id pattern, which the Orchestration Cluster
    // does not check for default role members either
    adminMembers("users", List.of("auth0|123"));

    // when
    start();

    // then
    assertThat(roles.getMembers("admin"))
        .containsExactly(new RoleMemberDto(EntityType.USER, "auth0|123"));
  }

  @Test
  void shouldRejectAnUnknownAdminMemberKindBeforeWritingAnything() {
    // given
    adminMembers("users", List.of("demo"));
    adminMembers("people", List.of("demo"));

    // when / then
    assertThatThrownBy(this::start).isInstanceOf(OptimizeConfigurationException.class);
    assertThat(roles.getAll()).isEmpty();
  }

  @Test
  void shouldRejectAComponentGrantOwnerIdTheOrchestrationClusterRejects() {
    // given
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getAuthorizations()
        .add(
            ConfiguredAuthorization.idBased(
                AuthorizationOwnerType.USER,
                "demo:user",
                AuthorizationResourceType.COMPONENT,
                "optimize",
                Set.of(PermissionType.ACCESS)));

    // when / then
    assertThatThrownBy(this::start)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("illegal characters");
    assertThat(authorizations.getAll()).isEmpty();
  }

  @Test
  void shouldIgnoreInvalidGrantsOnResourcesOptimizeDoesNotStore() {
    // given a grant for another app, which Optimize neither stores nor validates
    adminMembers("users", List.of("demo"));
    properties
        .getInitialization()
        .getAuthorizations()
        .add(
            ConfiguredAuthorization.wildcard(
                AuthorizationOwnerType.USER,
                "demo:user",
                AuthorizationResourceType.PROCESS_DEFINITION,
                Set.of(PermissionType.READ_PROCESS_DEFINITION)));

    // when / then
    start();
  }

  private static String adminRoleGrantId(final String component) {
    return CslAccessStoreInitializer.initializedAuthorization(
            AuthorizationOwnerType.ROLE,
            "admin",
            AuthorizationResourceType.COMPONENT,
            component,
            Set.of())
        .id();
  }

  private static AuthorizationDto adminGrantOnGroup(final String groupId) {
    return grantOnGroup(groupId, "optimize-admin");
  }

  private static AuthorizationDto accessGrantOnGroup(final String groupId) {
    return grantOnGroup(groupId, "optimize");
  }

  private static AuthorizationDto grantOnGroup(final String groupId, final String component) {
    return CslAccessStoreInitializer.initializedAuthorization(
        AuthorizationOwnerType.GROUP,
        groupId,
        AuthorizationResourceType.COMPONENT,
        component,
        Set.of(PermissionType.ACCESS));
  }

  private void adminMembers(final String kind, final Collection<String> memberIds) {
    properties
        .getInitialization()
        .getDefaultRoles()
        .computeIfAbsent("admin", ignored -> new LinkedHashMap<>())
        .put(kind, memberIds);
  }

  private void oidc(final Set<String> audiences, final String clientIdClaim) {
    properties.getAuthentication().setMethod(AuthenticationMethod.OIDC);
    properties.getAuthentication().getOidc().setAudiences(audiences);
    if (clientIdClaim != null) {
      properties.getAuthentication().getOidc().setClientIdClaim(clientIdClaim);
    }
  }

  private AuthorizationDto grantOn(final String resourceId) {
    return authorizations.getAll().stream()
        .filter(authorization -> authorization.resourceId().equals(resourceId))
        .findFirst()
        .orElseThrow();
  }

  private void start() {
    new CslAccessStoreInitializer(
            properties,
            roles,
            groups,
            tenants,
            mappingRules,
            authorizations,
            new AccessStoreValidation(properties, roles, groups, mappingRules))
        .afterSingletonsInstantiated();
  }
}
