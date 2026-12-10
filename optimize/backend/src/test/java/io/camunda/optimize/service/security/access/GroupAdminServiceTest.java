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

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import org.junit.jupiter.api.Test;

class GroupAdminServiceTest {

  private final InMemoryAccessStore.InMemoryAuthorizations authorizations =
      new InMemoryAccessStore.InMemoryAuthorizations();
  private final InMemoryAccessStore.InMemoryRoles roles = new InMemoryAccessStore.InMemoryRoles();
  private final InMemoryAccessStore.InMemoryGroups groups =
      new InMemoryAccessStore.InMemoryGroups();
  private final InMemoryAccessStore.InMemoryMappingRules mappingRules =
      new InMemoryAccessStore.InMemoryMappingRules();
  private final CamundaSecurityLibraryProperties properties =
      new CamundaSecurityLibraryProperties();
  private final AccessStoreValidation validation =
      new AccessStoreValidation(properties, roles, groups, mappingRules);
  private final OptimizeAdminHolders adminHolders =
      new OptimizeAdminHolders(
          authorizations, roles, groups, mappingRules, new CamundaSecurityLibraryProperties());
  private final AuthorizationAdminService authorizationService =
      new AuthorizationAdminService(authorizations, adminHolders, validation);
  private final GroupAdminService service =
      new GroupAdminService(groups, roles, authorizationService, adminHolders, validation);

  @Test
  void shouldRejectCreatingAGroupTwice() {
    // given
    service.createGroup(new GroupDto("devs", "Devs", null));

    // then
    assertThatThrownBy(() -> service.createGroup(new GroupDto("devs", "Devs", null)))
        .isInstanceOf(OptimizeConflictException.class);
  }

  @Test
  void shouldNotInheritTheGrantsLeftBehindByADeletedGroupWithTheSameId() {
    // given a grant that outlived its group, as a grant racing the group's deletion can
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));
    authorizationService.grant(AuthorizationOwnerType.GROUP, "devs", "optimize-admin");
    groups.delete("devs");

    // when
    service.createGroup(new GroupDto("devs", "Devs", null));

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
  }

  @Test
  void shouldNotInheritTheRoleMembershipsLeftBehindByADeletedGroupWithTheSameId() {
    // given a role membership that outlived its group, as one racing the group's deletion can
    service.createGroup(new GroupDto("devs", "Devs", null));
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.GROUP, "devs"));
    groups.delete("devs");

    // when
    service.createGroup(new GroupDto("devs", "Devs", null));

    // then
    assertThat(roles.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldKeepTheGrantsOfAnExistingGroupWhenCreatingItAgain() {
    // given
    service.createGroup(new GroupDto("devs", "Devs", null));
    authorizationService.grant(AuthorizationOwnerType.GROUP, "devs", "optimize");

    // when
    assertThatThrownBy(() -> service.createGroup(new GroupDto("devs", "Devs", null)))
        .isInstanceOf(OptimizeConflictException.class);

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("devs");
  }

  @Test
  void shouldDeleteAGroupWithItsMembersAuthorizationsAndRoleMemberships() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));
    service.addMember("devs", EntityType.USER, "alice");
    authorizationService.grant(AuthorizationOwnerType.GROUP, "devs", "optimize");
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.GROUP, "devs"));

    // when
    service.deleteGroup("devs");

    // then
    assertThat(groups.get("devs")).isEmpty();
    assertThat(groups.getMembers("devs")).isEmpty();
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
    assertThat(roles.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldAddAndRemoveMembers() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));

    // when
    service.addMember("devs", EntityType.CLIENT, "svc");

    // then
    assertThat(service.getMembers("devs"))
        .containsExactly(new GroupMemberDto(EntityType.CLIENT, "svc"));

    // when
    service.removeMember("devs", EntityType.CLIENT, "svc");

    // then
    assertThat(service.getMembers("devs")).isEmpty();
    assertThatThrownBy(() -> service.addMember("devs", EntityType.GROUP, "devs"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldCreateAGroupAndReadItBack() {
    // when
    final var created = service.createGroup(new GroupDto("devs", "Devs", "Developers"));

    // then
    assertThat(service.getGroup("devs")).isEqualTo(created);
    assertThat(service.getGroups()).containsExactly(created);
    assertThat(service.getMembers("devs")).isEmpty();
  }

  @Test
  void shouldAnswerNotFoundForAGroupThatDoesNotExist() {
    assertThatThrownBy(() -> service.getGroup("ghost"))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
    assertThatThrownBy(() -> service.addMember("ghost", EntityType.USER, "alice"))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
  }

  @Test
  void shouldRejectDeletingTheGroupThatIsTheLastOptimizeAdminHolder() {
    // given
    service.createGroup(new GroupDto("admins", "Admins", null));
    service.addMember("admins", EntityType.USER, "alice");
    authorizationService.grant(AuthorizationOwnerType.GROUP, "admins", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.GROUP, "admins", "optimize");

    // then
    assertThatThrownBy(() -> service.deleteGroup("admins")).isInstanceOf(BadRequestException.class);
    assertThat(groups.get("admins")).isPresent();
  }

  @Test
  void shouldRejectRemovingTheLastMemberOfTheOnlyOptimizeAdminGroup() {
    // given
    service.createGroup(new GroupDto("admins", "Admins", null));
    service.addMember("admins", EntityType.USER, "alice");
    authorizationService.grant(AuthorizationOwnerType.GROUP, "admins", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.GROUP, "admins", "optimize");

    // then
    assertThatThrownBy(() -> service.removeMember("admins", EntityType.USER, "alice"))
        .isInstanceOf(BadRequestException.class);
    assertThat(service.getMembers("admins")).hasSize(1);
  }

  @Test
  void shouldRejectAddingAMappingRuleThatDoesNotExist() {
    // given
    service.createGroup(new GroupDto("devs", "Devs", null));

    // then
    assertThatThrownBy(() -> service.addMember("devs", EntityType.MAPPING_RULE, "mr"))
        .isInstanceOf(NotFoundException.class);
    assertThat(groups.getMembers("devs")).isEmpty();
  }

  @Test
  void shouldAddAMappingRuleThatExists() {
    // given
    service.createGroup(new GroupDto("devs", "Devs", null));
    mappingRules.upsert(new MappingRuleDto("mr", "groups", "devs", "Devs"));

    // when
    service.addMember("devs", EntityType.MAPPING_RULE, "mr");

    // then
    assertThat(groups.getMembers("devs"))
        .containsExactly(new GroupMemberDto(EntityType.MAPPING_RULE, "mr"));
  }

  @Test
  void shouldRejectAGroupWithoutAName() {
    assertThatThrownBy(() -> service.createGroup(new GroupDto("devs", " ", null)))
        .isInstanceOf(BadRequestException.class);
    assertThat(groups.get("devs")).isEmpty();
  }

  @Test
  void shouldRejectAnIdThatCannotBeAddressedInAPath() {
    assertThatThrownBy(() -> service.createGroup(new GroupDto("ops/team", "Ops", null)))
        .isInstanceOf(BadRequestException.class);
  }

  /** Somebody who holds both, so that removing what a test removes never leaves nobody. */
  private void grantRootAdmin() {
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize");
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize-admin");
  }
}
