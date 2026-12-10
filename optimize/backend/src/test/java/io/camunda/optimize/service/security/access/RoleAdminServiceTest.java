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

class RoleAdminServiceTest {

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
  private final RoleAdminService service =
      new RoleAdminService(roles, authorizationService, adminHolders, validation);

  @Test
  void shouldRejectAMemberIdThatTheIdPatternDoesNotAllow() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));

    // when / then
    assertThatThrownBy(() -> service.addMember("ops", new RoleMemberDto(EntityType.USER, "a/b")))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectCreatingARoleTwice() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));

    // then
    assertThatThrownBy(() -> service.createRole(new RoleDto("ops", "Ops", null)))
        .isInstanceOf(OptimizeConflictException.class);
  }

  @Test
  void shouldDeleteARoleTogetherWithItsMembersAndItsAuthorizations() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));
    service.addMember("ops", new RoleMemberDto(EntityType.USER, "alice"));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "ops", "optimize");
    authorizationService.grant(AuthorizationOwnerType.USER, "bob", "optimize");

    // when
    service.deleteRole("ops");

    // then
    assertThat(roles.get("ops")).isEmpty();
    assertThat(roles.getMembers("ops")).isEmpty();
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("bob", "root");

    // and a role recreated with the same id starts clean
    service.createRole(new RoleDto("ops", "Ops", null));
    assertThat(service.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldNotInheritTheGrantsLeftBehindByADeletedRoleWithTheSameId() {
    // given a grant that outlived its role, as a grant racing the role's deletion can
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "ops", "optimize-admin");
    roles.delete("ops");

    // when
    service.createRole(new RoleDto("ops", "Ops", null));

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
  }

  @Test
  void shouldKeepTheGrantsOfAnExistingRoleWhenCreatingItAgain() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "ops", "optimize");

    // when
    assertThatThrownBy(() -> service.createRole(new RoleDto("ops", "Ops", null)))
        .isInstanceOf(OptimizeConflictException.class);

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("ops");
  }

  @Test
  void shouldRejectDeletingTheRoleThatIsTheLastOptimizeAdminHolder() {
    // given
    service.createRole(new RoleDto("admin", "Admin", null));
    service.addMember("admin", new RoleMemberDto(EntityType.USER, "alice"));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize");

    // then
    assertThatThrownBy(() -> service.deleteRole("admin")).isInstanceOf(BadRequestException.class);
    assertThat(roles.get("admin")).isPresent();
  }

  @Test
  void shouldDeleteTheAdminRoleWhileAnotherHolderRemains() {
    // given
    service.createRole(new RoleDto("admin", "Admin", null));
    service.addMember("admin", new RoleMemberDto(EntityType.USER, "alice"));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.USER, "bob", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.USER, "bob", "optimize");

    // when
    service.deleteRole("admin");

    // then
    assertThat(roles.get("admin")).isEmpty();
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("bob");
  }

  @Test
  void shouldRejectRemovingTheLastMemberOfTheOnlyOptimizeAdminRole() {
    // given
    service.createRole(new RoleDto("admin", "Admin", null));
    service.addMember("admin", new RoleMemberDto(EntityType.USER, "alice"));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize");

    // then
    assertThatThrownBy(
            () -> service.removeMember("admin", new RoleMemberDto(EntityType.USER, "alice")))
        .isInstanceOf(BadRequestException.class);
    assertThat(service.getMembers("admin")).hasSize(1);
  }

  @Test
  void shouldRemoveAMemberOfTheAdminRoleWhileAnotherMemberRemains() {
    // given
    service.createRole(new RoleDto("admin", "Admin", null));
    service.addMember("admin", new RoleMemberDto(EntityType.USER, "alice"));
    service.addMember("admin", new RoleMemberDto(EntityType.USER, "bob"));
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize-admin");

    // when
    service.removeMember("admin", new RoleMemberDto(EntityType.USER, "alice"));

    // then
    assertThat(service.getMembers("admin"))
        .containsExactly(new RoleMemberDto(EntityType.USER, "bob"));
  }

  @Test
  void shouldAddAndRemoveMembers() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));

    // when
    service.addMember("ops", new RoleMemberDto(EntityType.USER, "alice"));
    service.addMember("ops", new RoleMemberDto(EntityType.USER, "alice"));

    // then
    assertThat(service.getMembers("ops"))
        .containsExactly(new RoleMemberDto(EntityType.USER, "alice"));

    // when
    service.removeMember("ops", new RoleMemberDto(EntityType.USER, "alice"));

    // then
    assertThat(service.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldRejectAMemberOfTheWrongTypeOrOfAMissingRole() {
    service.createRole(new RoleDto("ops", "Ops", null));
    assertThatThrownBy(() -> service.addMember("ops", new RoleMemberDto(EntityType.ROLE, "x")))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(
            () -> service.addMember("ghost", new RoleMemberDto(EntityType.USER, "alice")))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldCreateARoleAndReadItBack() {
    // when
    final var created = service.createRole(new RoleDto("ops", "Ops", "Operations"));

    // then
    assertThat(created).isEqualTo(new RoleDto("ops", "Ops", "Operations"));
    assertThat(service.getRole("ops")).isEqualTo(created);
    assertThat(service.getRoles()).containsExactly(created);
    assertThat(service.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldAnswerNotFoundForARoleThatDoesNotExist() {
    assertThatThrownBy(() -> service.getRole("ghost")).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.deleteRole("ghost")).isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldRejectARoleWithABlankId() {
    assertThatThrownBy(() -> service.createRole(new RoleDto(" ", "Ops", null)))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectAnIdThatCannotBeAddressedInAPath() {
    assertThatThrownBy(() -> service.createRole(new RoleDto("ops/team", "Ops", null)))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectARoleWithoutAName() {
    assertThatThrownBy(() -> service.createRole(new RoleDto("ops", " ", null)))
        .isInstanceOf(BadRequestException.class);
    assertThat(roles.get("ops")).isEmpty();
  }

  @Test
  void shouldRejectAddingAGroupOrMappingRuleThatDoesNotExist() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));

    // then
    assertThatThrownBy(() -> service.addMember("ops", new RoleMemberDto(EntityType.GROUP, "devs")))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(
            () -> service.addMember("ops", new RoleMemberDto(EntityType.MAPPING_RULE, "mr")))
        .isInstanceOf(NotFoundException.class);
    assertThat(roles.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldAddAMappingRuleThatExists() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));
    mappingRules.upsert(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // when
    service.addMember("ops", new RoleMemberDto(EntityType.MAPPING_RULE, "mr"));

    // then
    assertThat(roles.getMembers("ops"))
        .containsExactly(new RoleMemberDto(EntityType.MAPPING_RULE, "mr"));
  }

  @Test
  void shouldAddAGroupFromTheGroupsClaimWithoutLookingItUp() {
    // given groups that come from the token, so the store holds none
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    service.createRole(new RoleDto("ops", "Ops", null));

    // when
    service.addMember("ops", new RoleMemberDto(EntityType.GROUP, "devs"));

    // then
    assertThat(roles.getMembers("ops"))
        .containsExactly(new RoleMemberDto(EntityType.GROUP, "devs"));
  }

  /** Somebody who holds both, so that removing what a test removes never leaves nobody. */
  private void grantRootAdmin() {
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize");
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize-admin");
  }
}
