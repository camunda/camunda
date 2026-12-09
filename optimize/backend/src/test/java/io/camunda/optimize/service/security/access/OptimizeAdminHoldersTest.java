/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryAuthorizations;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryGroups;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryMappingRules;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryRoles;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OptimizeAdminHoldersTest {

  private static final String OPTIMIZE = "optimize";
  private static final String OPTIMIZE_ADMIN = "optimize-admin";

  private final InMemoryRoles roles = new InMemoryRoles();
  private final InMemoryGroups groups = new InMemoryGroups();
  private final InMemoryMappingRules mappingRules = new InMemoryMappingRules();
  private final InMemoryAuthorizations authorizations = new InMemoryAuthorizations();
  private final CamundaSecurityLibraryProperties properties =
      new CamundaSecurityLibraryProperties();
  private final OptimizeAdminHolders holders =
      new OptimizeAdminHolders(authorizations, roles, groups, mappingRules, properties);

  @Test
  void shouldFindNobodyInAnEmptyStore() {
    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldFindAUserHoldingBoth() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE);
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE_ADMIN);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldNotFindAUserHoldingOnlyOptimizeAdmin() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE_ADMIN);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldNotFindAUserHoldingOnlyOptimize() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldNotAddUpTwoOwnersThatHoldOneEach() {
    // given
    grant(AuthorizationOwnerType.USER, "alice", OPTIMIZE);
    grant(AuthorizationOwnerType.USER, "bob", OPTIMIZE_ADMIN);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldCountAWildcardGrantForBothComponents() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", "*");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldIgnoreAGrantWithoutAccess() {
    // given
    authorizations.upsert(
        new AuthorizationDto(
            "1",
            AuthorizationOwnerType.USER,
            "demo",
            AuthorizationResourceType.COMPONENT,
            "*",
            Set.of(PermissionType.READ)));

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldCountAClientHoldingOnlyOptimizeAdmin() {
    // given a client needs no optimize grant until Authorization is enforced for clients
    grant(AuthorizationOwnerType.CLIENT, "service", OPTIMIZE_ADMIN);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldFindARoleWithAMember() {
    // given
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.USER, "demo"));
    grantBoth(AuthorizationOwnerType.ROLE, "ops");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldNotFindARoleWithoutMembers() {
    // given
    roles.upsert(new RoleDto("ops", "Ops", null));
    grantBoth(AuthorizationOwnerType.ROLE, "ops");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldNotFindAGrantOnARoleThatDoesNotExist() {
    // given a member left behind by a deleted role
    roles.addMember("ops", new RoleMemberDto(EntityType.USER, "demo"));
    grantBoth(AuthorizationOwnerType.ROLE, "ops");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldFindAGroupWithAMember() {
    // given
    groups.upsert(new GroupDto("admins", "Admins", null));
    groups.addMember("admins", new GroupMemberDto(EntityType.USER, "demo"));
    grantBoth(AuthorizationOwnerType.GROUP, "admins");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldNotFindAGroupWithoutMembers() {
    // given
    groups.upsert(new GroupDto("admins", "Admins", null));
    grantBoth(AuthorizationOwnerType.GROUP, "admins");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldFindAGroupFromTheTokenWhenAGroupsClaimIsConfigured() {
    // given group members come from the token, so Optimize cannot see them
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    grantBoth(AuthorizationOwnerType.GROUP, "admins");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldFindAMappingRuleThatExists() {
    // given
    mappingRules.upsert(new MappingRuleDto("finance", "department", "finance", "finance"));
    grantBoth(AuthorizationOwnerType.MAPPING_RULE, "finance");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldNotFindAGroupWhoseOnlyMemberIsAMissingMappingRule() {
    // given
    groups.upsert(new GroupDto("admins", "Admins", null));
    groups.addMember("admins", new GroupMemberDto(EntityType.MAPPING_RULE, "deleted"));
    grantBoth(AuthorizationOwnerType.GROUP, "admins");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldNotFindAMappingRuleThatWasDeleted() {
    // given
    grantBoth(AuthorizationOwnerType.MAPPING_RULE, "finance");

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  @Test
  void shouldNotFindAnybodyAfterTheOnlyAdminGrantIsRemoved() {
    // given
    final AuthorizationDto admin = grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE_ADMIN);
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdminAfterNodeRemoval(g -> g.id().equals(admin.id())))
        .isFalse();
  }

  @Test
  void shouldNotFindAnybodyAfterTheOnlyOptimizeGrantIsRemoved() {
    // given
    grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE_ADMIN);
    final AuthorizationDto access = grant(AuthorizationOwnerType.USER, "demo", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdminAfterNodeRemoval(g -> g.id().equals(access.id())))
        .isFalse();
  }

  @Test
  void shouldFindTheOtherAdminAfterOneIsRemoved() {
    // given
    grantBoth(AuthorizationOwnerType.USER, "alice");
    grantBoth(AuthorizationOwnerType.USER, "bob");

    // when / then
    assertThat(
            holders.existAtLeastOneAdminAfterNodeRemoval(
                g -> g.ownerId().equals("alice") && g.resourceId().equals(OPTIMIZE_ADMIN)))
        .isTrue();
  }

  @Test
  void shouldFindAClientThatGetsOnlyOptimizeAdminThroughARole() {
    // given
    roles.upsert(new RoleDto("automation", "Automation", null));
    roles.addMember("automation", new RoleMemberDto(EntityType.CLIENT, "svc"));
    grant(AuthorizationOwnerType.ROLE, "automation", OPTIMIZE_ADMIN);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldFindAClientThatGetsOnlyOptimizeAdminThroughAGroup() {
    // given
    groups.upsert(new GroupDto("automation", "Automation", null));
    groups.addMember("automation", new GroupMemberDto(EntityType.CLIENT, "svc"));
    grant(AuthorizationOwnerType.GROUP, "automation", OPTIMIZE_ADMIN);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldFindAUserHoldingOptimizeAdminDirectlyAndOptimizeThroughARole() {
    // given
    grant(AuthorizationOwnerType.USER, "alice", OPTIMIZE_ADMIN);
    roles.upsert(new RoleDto("analysts", "Analysts", null));
    roles.addMember("analysts", new RoleMemberDto(EntityType.USER, "alice"));
    grant(AuthorizationOwnerType.ROLE, "analysts", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldFindARoleMemberHoldingOptimizeThroughAGroup() {
    // given
    roles.upsert(new RoleDto("admins", "Admins", null));
    roles.addMember("admins", new RoleMemberDto(EntityType.USER, "alice"));
    grant(AuthorizationOwnerType.ROLE, "admins", OPTIMIZE_ADMIN);
    groups.upsert(new GroupDto("analysts", "Analysts", null));
    groups.addMember("analysts", new GroupMemberDto(EntityType.USER, "alice"));
    grant(AuthorizationOwnerType.GROUP, "analysts", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldNotFindAnAdminWhoseOnlyPathIsAGroupThatIsRemoved() {
    // given alice is the only member of the group, the group the only member of the role, and the
    // role holds both grants
    roles.upsert(new RoleDto("admins", "Admins", null));
    roles.addMember("admins", new RoleMemberDto(EntityType.GROUP, "analysts"));
    groups.upsert(new GroupDto("analysts", "Analysts", null));
    groups.addMember("analysts", new GroupMemberDto(EntityType.USER, "alice"));
    grant(AuthorizationOwnerType.ROLE, "admins", OPTIMIZE_ADMIN);
    grant(AuthorizationOwnerType.ROLE, "admins", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
    assertThat(
            holders.existAtLeastOneAdminAfterNodeRemoval(g -> false, EntityType.GROUP, "analysts"))
        .isFalse();
  }

  @Test
  void shouldNotCountOptimizeThatAUserOnlyGetsThroughAGroupThatIsRemoved() {
    // given alice holds optimize-admin directly and gets optimize through the group's role
    grant(AuthorizationOwnerType.USER, "alice", OPTIMIZE_ADMIN);
    groups.upsert(new GroupDto("analysts", "Analysts", null));
    groups.addMember("analysts", new GroupMemberDto(EntityType.USER, "alice"));
    roles.upsert(new RoleDto("readers", "Readers", null));
    roles.addMember("readers", new RoleMemberDto(EntityType.GROUP, "analysts"));
    grant(AuthorizationOwnerType.ROLE, "readers", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isTrue();
    assertThat(
            holders.existAtLeastOneAdminAfterNodeRemoval(g -> false, EntityType.GROUP, "analysts"))
        .isFalse();
  }

  @Test
  void shouldNotFindARoleMemberWhenOnlyAnotherMemberHoldsOptimize() {
    // given alice reaches optimize-admin through the role, but only bob holds optimize
    roles.upsert(new RoleDto("admins", "Admins", null));
    roles.addMember("admins", new RoleMemberDto(EntityType.USER, "alice"));
    grant(AuthorizationOwnerType.ROLE, "admins", OPTIMIZE_ADMIN);
    grant(AuthorizationOwnerType.USER, "bob", OPTIMIZE);

    // when / then
    assertThat(holders.existAtLeastOneAdmin()).isFalse();
  }

  private void grantBoth(final AuthorizationOwnerType ownerType, final String ownerId) {
    grant(ownerType, ownerId, OPTIMIZE);
    grant(ownerType, ownerId, OPTIMIZE_ADMIN);
  }

  private AuthorizationDto grant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    final AuthorizationDto grant =
        CslAccessStoreInitializer.initializedAuthorization(
            ownerType,
            ownerId,
            AuthorizationResourceType.COMPONENT,
            component,
            Set.of(PermissionType.ACCESS));
    authorizations.upsert(grant);
    return grant;
  }
}
