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
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.Set;
import org.junit.jupiter.api.Test;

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
          roles,
          groups,
          mappingRules,
          adminHolders,
          properties,
          new AccessAdminValidation(properties));

  @Test
  void shouldGrantAndRevokeAccessToAUser() {
    // given
    grantRootAdmin();

    // when
    final var grant = service.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // then the grant is listed with the id that revokes it
    assertThat(service.getAuthorizations())
        .filteredOn(a -> a.ownerId().equals("alice"))
        .singleElement()
        .satisfies(
            a -> {
              assertThat(a.id()).isEqualTo(grant.id());
              assertThat(a.ownerId()).isEqualTo("alice");
              assertThat(a.resourceId()).isEqualTo("optimize");
            });

    // when
    service.revoke(grant.id());

    // then
    assertThat(service.getAuthorizations()).extracting("ownerId").containsOnly("root");
  }

  @Test
  void shouldGrantTwiceWithoutDuplicating() {
    // when
    service.grant(AuthorizationOwnerType.CLIENT, "svc", "optimize-admin");
    service.grant(AuthorizationOwnerType.CLIENT, "svc", "optimize-admin");

    // then
    assertThat(service.getAuthorizations()).hasSize(1);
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
  void shouldRejectAnUnknownComponentAndNonOwnerTypes() {
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.USER, "alice", "operate"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.UNSPECIFIED, "a", "optimize"))
        .isInstanceOf(BadRequestException.class);
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.TENANT, "a", "optimize"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectAnOwnerIdThatTheIdPatternDoesNotAllow() {
    // when / then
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
    assertThat(service.getAuthorizations())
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
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize-admin");

    // when
    revoke(AuthorizationOwnerType.USER, "alice", "optimize-admin");

    // then
    assertThat(service.getAuthorizations())
        .extracting("ownerId", "resourceId")
        .containsExactlyInAnyOrder(
            tuple("alice", "optimize"), tuple("bob", "optimize"), tuple("bob", "optimize-admin"));
  }

  @Test
  void shouldRejectRevokingTheLastOptimizeAdminGrant() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // then
    assertThatThrownBy(() -> revoke(AuthorizationOwnerType.USER, "alice", "optimize-admin"))
        .isInstanceOf(BadRequestException.class);
    assertThat(authorizations.getAll()).hasSize(2);
  }

  @Test
  void shouldRevokeAnOptimizeAdminGrantWhileAnotherHolderRemains() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.CLIENT, "svc", "optimize-admin");
    service.grant(AuthorizationOwnerType.CLIENT, "svc", "optimize");

    // when
    revoke(AuthorizationOwnerType.USER, "alice", "optimize-admin");

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("svc");
  }

  @Test
  void shouldNotCountARoleWithoutMembersAsAnOptimizeAdminHolder() {
    // given
    roles.upsert(new io.camunda.optimize.dto.optimize.access.RoleDto("ops", "Ops", null));
    service.grant(AuthorizationOwnerType.ROLE, "ops", "optimize-admin");
    service.grant(AuthorizationOwnerType.ROLE, "ops", "optimize");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // then the role reaches nobody, so alice is the last holder
    assertThatThrownBy(() -> revoke(AuthorizationOwnerType.USER, "alice", "optimize-admin"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectRevokingTheOptimizeGrantOfTheLastAdmin() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // then alice would keep optimize-admin but could no longer reach the admin API
    assertThatThrownBy(() -> revoke(AuthorizationOwnerType.USER, "alice", "optimize"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldNotCountAnAdminWhoseOptimizeAccessBelongsToSomeoneElse() {
    // given alice administers, bob has access, and nobody has both
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");
    service.grant(AuthorizationOwnerType.USER, "bob", "optimize-admin");

    // when bob, who has no optimize grant, is not a holder, so alice is the last one
    assertThatThrownBy(() -> revoke(AuthorizationOwnerType.USER, "alice", "optimize"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldCountAClientWithOnlyOptimizeAdminAsAHolder() {
    // given a client that administers without an optimize grant, which the API allows for now
    service.grant(AuthorizationOwnerType.CLIENT, "svc", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    service.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // when alice's admin grant goes, the client remains
    revoke(AuthorizationOwnerType.USER, "alice", "optimize-admin");

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").contains("svc");
  }

  @Test
  void shouldRevokeAWildcardGrantWhileAnotherHolderRemains() {
    // given a grant on every component, as the initialization config can create
    service.grant(AuthorizationOwnerType.USER, "alice", "*");
    service.grant(AuthorizationOwnerType.USER, "bob", "*");

    // when
    revoke(AuthorizationOwnerType.USER, "alice", "*");

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsExactly("bob");
  }

  @Test
  void shouldRejectRevokingTheLastWildcardGrant() {
    // given
    service.grant(AuthorizationOwnerType.USER, "alice", "*");

    // then
    assertThatThrownBy(() -> revoke(AuthorizationOwnerType.USER, "alice", "*"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectGrantingAccessToAGroupThatIsNotStored() {
    assertThatThrownBy(() -> service.grant(AuthorizationOwnerType.GROUP, "ghosts", "optimize"))
        .isInstanceOf(NotFoundException.class);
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
            roles,
            groups,
            mappingRules,
            adminHolders,
            properties,
            new AccessAdminValidation(properties));

    // when
    final var grant = service.grant(AuthorizationOwnerType.GROUP, "/finance/admins", "optimize");

    // then the id is derived from the owner, so granting twice is one grant
    assertThat(grant.id()).matches("[0-9a-f-]{36}");
    assertThat(service.grant(AuthorizationOwnerType.GROUP, "/finance/admins", "optimize").id())
        .isEqualTo(grant.id());
    assertThat(authorizations.getAll()).hasSize(1);
  }

  @Test
  void shouldIgnoreRevokingAnUnknownId() {
    service.revoke("unknown");

    assertThat(authorizations.getAll()).isEmpty();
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
        service.getAuthorizations().stream()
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
}
