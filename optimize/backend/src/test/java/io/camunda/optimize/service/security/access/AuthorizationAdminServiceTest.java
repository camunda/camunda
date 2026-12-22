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
import io.camunda.optimize.dto.optimize.access.AuthorizationFilter;
import io.camunda.optimize.dto.optimize.access.AuthorizationSearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AuthorizationAdminServiceTest {

  private final InMemoryAccessStore.InMemoryAuthorizations authorizations =
      new InMemoryAccessStore.InMemoryAuthorizations();
  private final InMemoryAccessStore.InMemoryRoles roles = new InMemoryAccessStore.InMemoryRoles();
  private final InMemoryAccessStore.InMemoryGroups groups =
      new InMemoryAccessStore.InMemoryGroups();
  private final InMemoryAccessStore.InMemoryMappingRules mappingRules =
      new InMemoryAccessStore.InMemoryMappingRules();
  private final CamundaSecurityLibraryProperties properties =
      new CamundaSecurityLibraryProperties();
  private final OptimizeAdminHolders adminHolders =
      new OptimizeAdminHolders(authorizations, roles, groups, mappingRules, properties);
  private final AuthorizationAdminService service =
      new AuthorizationAdminService(
          authorizations,
          adminHolders,
          new AccessStoreValidation(properties, roles, groups, mappingRules));

  @Test
  void shouldReturnTheRequestedPageAndTheTotalOfAllMatches() {
    // given
    roles.upsert(new RoleDto("admin", "Admin", null));
    service.grant(AuthorizationOwnerType.USER, "admin", "optimize");
    service.grant(AuthorizationOwnerType.USER, "admin", "optimize-admin");
    service.grant(AuthorizationOwnerType.ROLE, "admin", "optimize");

    // when
    final var page =
        service.search(
            new AuthorizationSearchQueryRequest(
                new AuthorizationFilter(null, "admin", null), new SearchQueryPage(1, 1)));

    // then
    assertThat(page.items()).hasSize(1);
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldSearchAuthorizationsByEveryGivenFilter() {
    // given an owner id shared by a user and a role
    roles.upsert(new RoleDto("admin", "Admin", null));
    service.grant(AuthorizationOwnerType.USER, "admin", "optimize");
    service.grant(AuthorizationOwnerType.USER, "admin", "optimize-admin");
    service.grant(AuthorizationOwnerType.ROLE, "admin", "optimize");

    // when
    final var userGrants = searchAll(AuthorizationOwnerType.USER, "admin", List.of());
    final var optimizeGrants = searchAll(AuthorizationOwnerType.USER, "admin", List.of("optimize"));
    final var adminOwnedGrants = searchAll(null, "admin", List.of());

    // then
    assertThat(userGrants).extracting("resourceId").containsOnly("optimize", "optimize-admin");
    assertThat(optimizeGrants).singleElement().extracting("resourceId").isEqualTo("optimize");
    assertThat(adminOwnedGrants).hasSize(3);
  }

  @Test
  void shouldNotCountAdminAndAccessGrantedToDifferentOwners() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize");

    // then nobody holds both
    assertThat(adminHolders.existAtLeastOneAdmin()).isFalse();

    // when alice also gets access
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // then
    assertThat(adminHolders.existAtLeastOneAdmin()).isTrue();
  }

  @Test
  void shouldRejectAnInvalidGrant() {
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.USER, "alice", "operate"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.USER, "alice", null))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.UNSPECIFIED, "a", "optimize"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.TENANT, "a", "optimize"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.USER, "a/b", "optimize"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectAGrantToAnOwnerThatDoesNotExist() {
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.ROLE, "ghost", "optimize"))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.GROUP, "ghost", "optimize"))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(
            () -> service.grant(AuthorizationOwnerType.MAPPING_RULE, "ghost", "optimize"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldDeleteOnlyTheAuthorizationsOfTheGivenOwner() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize");

    // when
    service.deleteAllOf(AuthorizationOwnerType.USER, "alice");

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsExactly("bob");
  }

  @Test
  void shouldGrantAccessToAnExistingRoleGroupAndMappingRule() {
    // given
    roles.upsert(new io.camunda.optimize.dto.optimize.access.RoleDto("ops", "Ops", null));
    groups.upsert(new io.camunda.optimize.dto.optimize.access.GroupDto("devs", "Devs", null));
    mappingRules.upsert(
        new io.camunda.optimize.dto.optimize.access.MappingRuleDto("mr", "g", "v", "Mr"));

    // when
    service.grant(AuthorizationOwnerType.ROLE, "ops", "optimize");
    service.grant(AuthorizationOwnerType.GROUP, "devs", "optimize");
    service.grant(AuthorizationOwnerType.MAPPING_RULE, "mr", "optimize-admin");

    // then
    assertThat(searchAll(null, null, List.of()))
        .extracting("ownerType", "ownerId", "resourceId")
        .containsExactlyInAnyOrder(
            tuple(AuthorizationOwnerType.ROLE, "ops", "optimize"),
            tuple(AuthorizationOwnerType.GROUP, "devs", "optimize"),
            tuple(AuthorizationOwnerType.MAPPING_RULE, "mr", "optimize-admin"));
  }

  @Test
  void shouldKeepTheOtherGrantsWhenOneIsRevoked() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");
    final var aliceAdmin = service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize-admin");

    // when revoking by the id the grant returned
    service.revoke(aliceAdmin.id());

    // then
    assertThat(searchAll(null, null, List.of()))
        .extracting("ownerId", "resourceId")
        .containsExactlyInAnyOrder(
            tuple("alice", "optimize"), tuple("bob", "optimize"), tuple("bob", "optimize-admin"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"optimize", "optimize-admin"})
  void shouldRejectRevokingAGrantOfTheAdminRole(final String component) {
    // given
    roles.upsert(new io.camunda.optimize.dto.optimize.access.RoleDto("admin", "Admin", null));
    service.grant(AuthorizationOwnerType.ROLE, "admin", component);

    // then
    assertThatThrownBy(() -> revoke(AuthorizationOwnerType.ROLE, "admin", component))
        .isInstanceOf(BadRequestException.class);
    assertThat(authorizations.getAll()).hasSize(1);
  }

  @Test
  void shouldRevokeAGrantOfAnotherRole() {
    // given
    roles.upsert(new io.camunda.optimize.dto.optimize.access.RoleDto("ops", "Ops", null));
    service.grant(AuthorizationOwnerType.ROLE, "ops", "optimize-admin");

    // when
    revoke(AuthorizationOwnerType.ROLE, "ops", "optimize-admin");

    // then
    assertThat(authorizations.getAll()).isEmpty();
  }

  @Test
  void shouldRevokeTheOnlyOptimizeAdminGrantOfAUser() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");

    // when
    revoke(AuthorizationOwnerType.USER, "alice", "optimize-admin");

    // then
    assertThat(authorizations.getAll()).isEmpty();
  }

  @Test
  void shouldGrantAccessToAGroupFromTheGroupsClaimWithoutStoringIt() {
    // given group members come from the token, so the group is not stored
    properties.getAuthentication().getOidc().setGroupsClaim("groups");

    // when
    service.grant(AuthorizationOwnerType.GROUP, "token-group", "optimize");

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsExactly("token-group");
  }

  @Test
  void shouldGiveAGrantAnIdThatIsSafeInAPath() {
    // given a group from a groups claim, whose id holds slashes; the claim is read when the
    // validation is built, as it is bound before the beans exist
    properties.getAuthentication().getOidc().setGroupsClaim("groups");
    final var service =
        new AuthorizationAdminService(
            authorizations,
            adminHolders,
            new AccessStoreValidation(properties, roles, groups, mappingRules));

    // when
    final var grant = service.grant(AuthorizationOwnerType.GROUP, "/finance/admins", "optimize");

    // then the id is derived from the owner, so granting twice is one grant
    assertThat(grant.id()).matches("[0-9a-f-]{36}");
    assertThat(service.grant(AuthorizationOwnerType.GROUP, "/finance/admins", "optimize").id())
        .isEqualTo(grant.id());
    assertThat(authorizations.getAll()).hasSize(1);
  }

  @Test
  void shouldRejectRevokingAnUnknownId() {
    // when / then
    assertThatThrownBy(() -> service.revoke("unknown"))
        .isInstanceOf(NotFoundException.class)
        .hasMessageContaining("unknown");
  }

  @Test
  void shouldRejectAGrantWithoutAComponent() {
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.USER, "alice", null))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRevokeAGrantOnAnotherComponentThatTheConfigStored() {
    // given a grant from camunda.security.initialization that Optimize does not decide on
    grantRootAdmin();
    authorizations.upsert(
        new AuthorizationDto(
            "granted-by-config",
            AuthorizationOwnerType.USER,
            "alice",
            AuthorizationResourceType.COMPONENT,
            "operate",
            Set.of(PermissionType.ACCESS)));

    // when
    service.revoke("granted-by-config");

    // then it is removed, although the grant API would not create it
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
  }

  /** Revokes the grant of the owner on the component, by the id the list shows for it. */
  private void revoke(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    final var grant =
        searchAll(null, null, List.of()).stream()
            .filter(
                a ->
                    a.ownerType() == ownerType
                        && a.ownerId().equals(ownerId)
                        && a.resourceId().equals(component))
            .findFirst()
            .orElseThrow();
    service.revoke(grant.id());
  }

  /** Somebody who holds both, so that removing what a test removes never leaves nobody. */
  private void grantRootAdmin() {
    service.grant(AuthorizationOwnerType.USER, "root", "optimize");
    service.grant(AuthorizationOwnerType.USER, "root", "optimize-admin");
  }

  private List<AuthorizationDto> searchAll(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final List<String> resourceIds) {
    return service
        .search(
            new AuthorizationSearchQueryRequest(
                new AuthorizationFilter(ownerType, ownerId, resourceIds),
                new SearchQueryPage(0, 100)))
        .items();
  }
}
