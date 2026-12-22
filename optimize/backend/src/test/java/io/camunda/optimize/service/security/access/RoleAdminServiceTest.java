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
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class RoleAdminServiceTest {

  private final InMemoryAccessStore.InMemoryAuthorizations authorizations =
      new InMemoryAccessStore.InMemoryAuthorizations();
  private final InMemoryAccessStore.InMemoryRoles roles = new InMemoryAccessStore.InMemoryRoles();
  private final InMemoryAccessStore.InMemoryTenants tenants =
      new InMemoryAccessStore.InMemoryTenants();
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
      new RoleAdminService(roles, tenants, authorizationService, adminHolders, validation);

  @Test
  void shouldRejectAMemberIdThatTheIdPatternDoesNotAllow() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));

    // when / then
    assertThatThrownBy(() -> service.addMember("ops", EntityType.USER, "a/b"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldDeleteARoleTogetherWithItsMembersAndItsAuthorizations() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));
    service.addMember("ops", EntityType.USER, "alice");
    authorizationService.grant(AuthorizationOwnerType.ROLE, "ops", "optimize");
    authorizationService.grant(AuthorizationOwnerType.USER, "bob", "optimize");

    // when
    service.deleteRole("ops");

    // then
    assertThat(roles.get("ops")).isEmpty();
    assertThat(roles.getMembers("ops")).isEmpty();
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("bob", "root");
  }

  @Test
  void shouldCutADeletedRoleFromItsTenants() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));
    tenants.upsert(new TenantDto("finance", "Finance", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.ROLE, "ops"));
    tenants.addMember("finance", new TenantMemberDto(EntityType.USER, "ops"));

    // when
    service.deleteRole("ops");

    // then
    assertThat(tenants.getMembers("finance"))
        .containsExactly(new TenantMemberDto(EntityType.USER, "ops"));
  }

  @Test
  void shouldNotInheritTheTenantsLeftBehindByADeletedRoleWithTheSameId() {
    // given
    tenants.upsert(new TenantDto("finance", "Finance", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.ROLE, "ops"));

    // when
    service.createRole(new RoleDto("ops", "Ops", null));

    // then
    assertThat(tenants.getMembers("finance")).isEmpty();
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
  void shouldRejectDeletingTheAdminRole() {
    // given
    service.createRole(new RoleDto("admin", "Admin", null));

    // then
    assertThatThrownBy(() -> service.deleteRole("admin")).isInstanceOf(BadRequestException.class);
    assertThat(roles.get("admin")).isPresent();
  }

  @Test
  void shouldRemoveEveryMemberOfTheAdminRole() {
    // given
    service.createRole(new RoleDto("admin", "Admin", null));
    service.addMember("admin", EntityType.USER, "alice");
    authorizationService.grant(AuthorizationOwnerType.ROLE, "admin", "optimize-admin");

    // when, as in the Orchestration Cluster
    service.removeMember("admin", EntityType.USER, "alice");

    // then
    assertThat(membersOf("admin")).isEmpty();
  }

  @Test
  void shouldAddAndRemoveMembers() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));

    // when
    service.addMember("ops", EntityType.USER, "alice");

    // then
    assertThat(membersOf("ops")).containsExactly(new RoleMemberDto(EntityType.USER, "alice"));

    // when
    service.removeMember("ops", EntityType.USER, "alice");

    // then
    assertThat(membersOf("ops")).isEmpty();
  }

  @Test
  void shouldReturnTheRequestedPageOfRolesWithTheTotalOfAllRoles() {
    // given
    service.createRole(new RoleDto("c", "C", null));
    service.createRole(new RoleDto("a", "A", null));
    service.createRole(new RoleDto("b", "B", null));

    // when
    final var page = service.getRoles(new SearchQueryRequest<>(null, new SearchQueryPage(1, 1)));

    // then
    assertThat(page.items()).extracting(RoleDto::roleId).containsExactly("b");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldReturnTheRequestedPageOfTheMembersOfOneType() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));
    service.addMember("ops", EntityType.USER, "carol");
    service.addMember("ops", EntityType.USER, "alice");
    service.addMember("ops", EntityType.USER, "bob");
    service.addMember("ops", EntityType.CLIENT, "alice");

    // when
    final var page =
        service.getMembers(
            "ops", EntityType.USER, new SearchQueryRequest<>(null, new SearchQueryPage(1, 2)));

    // then
    assertThat(page.items()).extracting(RoleMemberDto::memberId).containsExactly("bob", "carol");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldListTheFirstPageOfTheDefaultSizeWhenNoPageIsRequested() {
    // given
    for (int i = 0; i <= SearchQueryPage.DEFAULT_LIMIT; i++) {
      service.createRole(new RoleDto("role-" + i, "Role " + i, null));
    }

    // when
    final var page = service.getRoles(new SearchQueryRequest<>(null, null));

    // then
    assertThat(page.items()).hasSize(SearchQueryPage.DEFAULT_LIMIT);
    assertThat(page.items()).first().extracting(RoleDto::roleId).isEqualTo("role-0");
    assertThat(page.page().totalItems()).isEqualTo(SearchQueryPage.DEFAULT_LIMIT + 1);
  }

  @Test
  void shouldRejectAddingAMemberThatIsAlreadyInTheRole() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));
    service.addMember("ops", EntityType.USER, "alice");

    // when / then
    assertThatThrownBy(() -> service.addMember("ops", EntityType.USER, "alice"))
        .isInstanceOf(OptimizeConflictException.class);
  }

  @Test
  void shouldRejectRemovingAMemberThatIsNotInTheRole() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));

    // when / then
    assertThatThrownBy(() -> service.removeMember("ops", EntityType.USER, "alice"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldRejectAMemberOfTheWrongTypeOrOfAMissingRole() {
    service.createRole(new RoleDto("ops", "Ops", null));
    assertThatThrownBy(() -> service.addMember("ops", EntityType.ROLE, "x"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.addMember("ghost", EntityType.USER, "alice"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldCreateARoleAndReadItBack() {
    // when
    final var created = service.createRole(new RoleDto("ops", "Ops", "Operations"));

    // then
    assertThat(created).isEqualTo(new RoleDto("ops", "Ops", "Operations"));
    assertThat(service.getRole("ops")).isEqualTo(created);
    assertThat(
            service.getRoles(new SearchQueryRequest<>(null, new SearchQueryPage(0, 100))).items())
        .containsExactly(created);
    assertThat(membersOf("ops")).isEmpty();
  }

  @Test
  void shouldUpdateTheNameAndDescriptionAndKeepTheMembers() {
    // given
    grantRootAdmin();
    service.createRole(new RoleDto("ops", "Ops", null));
    service.addMember("ops", EntityType.USER, "alice");

    // when
    final var updated = service.updateRole(new RoleDto("ops", "Operations", "Runs it"));

    // then
    assertThat(updated).isEqualTo(new RoleDto("ops", "Operations", "Runs it"));
    assertThat(service.getRole("ops")).isEqualTo(updated);
    assertThat(membersOf("ops")).containsExactly(new RoleMemberDto(EntityType.USER, "alice"));
    assertThatThrownBy(() -> service.updateRole(new RoleDto("ghost", "Ghost", null)))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldAnswerNotFoundForARoleThatDoesNotExist() {
    assertThatThrownBy(() -> service.getRole("ghost")).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.deleteRole("ghost")).isInstanceOf(NotFoundException.class);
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
    assertThatThrownBy(() -> service.addMember("ops", EntityType.GROUP, "devs"))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.addMember("ops", EntityType.MAPPING_RULE, "mr"))
        .isInstanceOf(NotFoundException.class);
    assertThat(roles.getMembers("ops")).isEmpty();
  }

  @Test
  void shouldAddAMappingRuleThatExists() {
    // given
    service.createRole(new RoleDto("ops", "Ops", null));
    mappingRules.upsert(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // when
    service.addMember("ops", EntityType.MAPPING_RULE, "mr");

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
    service.addMember("ops", EntityType.GROUP, "devs");

    // then
    assertThat(roles.getMembers("ops"))
        .containsExactly(new RoleMemberDto(EntityType.GROUP, "devs"));
  }

  /** Somebody who holds both, so that removing what a test removes never leaves nobody. */
  private void grantRootAdmin() {
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize");
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize-admin");
  }

  private List<RoleMemberDto> membersOf(final String roleId) {
    return Stream.of(EntityType.values())
        .flatMap(
            type ->
                service
                    .getMembers(
                        roleId, type, new SearchQueryRequest<>(null, new SearchQueryPage(0, 100)))
                    .items()
                    .stream())
        .sorted(
            Comparator.comparing(RoleMemberDto::memberId).thenComparing(RoleMemberDto::memberType))
        .toList();
  }
}
