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

class GroupAdminServiceTest {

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
  private final GroupAdminService service =
      new GroupAdminService(groups, roles, tenants, authorizationService, validation);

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
  void shouldNotInheritTheMembershipsLeftBehindByADeletedGroupWithTheSameId() {
    // given memberships that outlived their group, as ones racing the group's deletion can
    service.createGroup(new GroupDto("devs", "Devs", null));
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.GROUP, "devs"));
    tenants.upsert(new TenantDto("finance", "Finance", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.GROUP, "devs"));
    groups.delete("devs");

    // when
    service.createGroup(new GroupDto("devs", "Devs", null));

    // then
    assertThat(roles.getMembers("ops")).isEmpty();
    assertThat(tenants.getMembers("finance")).isEmpty();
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
  void shouldDeleteAGroupWithItsMembersAuthorizationsAndRoleAndTenantMemberships() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));
    service.addMember("devs", EntityType.USER, "alice");
    authorizationService.grant(AuthorizationOwnerType.GROUP, "devs", "optimize");
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.GROUP, "devs"));
    tenants.upsert(new TenantDto("finance", "Finance", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.GROUP, "devs"));
    tenants.addMember("finance", new TenantMemberDto(EntityType.USER, "devs"));

    // when
    service.deleteGroup("devs");

    // then
    assertThat(groups.get("devs")).isEmpty();
    assertThat(groups.getMembers("devs")).isEmpty();
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
    assertThat(roles.getMembers("ops")).isEmpty();
    assertThat(tenants.getMembers("finance"))
        .containsExactly(new TenantMemberDto(EntityType.USER, "devs"));
  }

  @Test
  void shouldAddAndRemoveMembers() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));

    // when
    service.addMember("devs", EntityType.CLIENT, "svc");

    // then
    assertThat(membersOf("devs")).containsExactly(new GroupMemberDto(EntityType.CLIENT, "svc"));

    // when
    service.removeMember("devs", EntityType.CLIENT, "svc");

    // then
    assertThat(membersOf("devs")).isEmpty();
    assertThatThrownBy(() -> service.addMember("devs", EntityType.GROUP, "devs"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectAddingAMemberThatIsAlreadyInTheGroup() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));
    service.addMember("devs", EntityType.USER, "alice");

    // when / then
    assertThatThrownBy(() -> service.addMember("devs", EntityType.USER, "alice"))
        .isInstanceOf(OptimizeConflictException.class);
  }

  @Test
  void shouldRejectRemovingAMemberThatIsNotInTheGroup() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));

    // when / then
    assertThatThrownBy(() -> service.removeMember("devs", EntityType.USER, "alice"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldCreateAGroupAndReadItBack() {
    // when
    final var created = service.createGroup(new GroupDto("devs", "Devs", "Developers"));

    // then
    assertThat(service.getGroup("devs")).isEqualTo(created);
    assertThat(service.getGroups(new SearchQueryRequest(new SearchQueryPage(0, 100))).items())
        .containsExactly(created);
    assertThat(membersOf("devs")).isEmpty();
  }

  @Test
  void shouldUpdateTheNameAndDescriptionAndKeepTheMembers() {
    // given
    grantRootAdmin();
    service.createGroup(new GroupDto("devs", "Devs", null));
    service.addMember("devs", EntityType.CLIENT, "svc");

    // when
    final var updated = service.updateGroup(new GroupDto("devs", "Developers", "Writes code"));

    // then
    assertThat(updated).isEqualTo(new GroupDto("devs", "Developers", "Writes code"));
    assertThat(service.getGroup("devs")).isEqualTo(updated);
    assertThat(membersOf("devs")).containsExactly(new GroupMemberDto(EntityType.CLIENT, "svc"));
    assertThatThrownBy(() -> service.updateGroup(new GroupDto("ghost", "Ghost", null)))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldReturnTheRequestedPageOfGroupsWithTheTotalOfAllGroups() {
    // given
    service.createGroup(new GroupDto("c", "C", null));
    service.createGroup(new GroupDto("a", "A", null));
    service.createGroup(new GroupDto("b", "B", null));

    // when
    final var page = service.getGroups(new SearchQueryRequest(new SearchQueryPage(1, 1)));

    // then
    assertThat(page.items()).extracting(GroupDto::groupId).containsExactly("b");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldReturnTheRequestedPageOfTheMembersOfOneType() {
    // given
    service.createGroup(new GroupDto("devs", "Devs", null));
    service.addMember("devs", EntityType.CLIENT, "carol");
    service.addMember("devs", EntityType.CLIENT, "alice");
    service.addMember("devs", EntityType.CLIENT, "bob");
    service.addMember("devs", EntityType.USER, "alice");

    // when
    final var page =
        service.getMembers(
            "devs", EntityType.CLIENT, new SearchQueryRequest(new SearchQueryPage(1, 2)));

    // then
    assertThat(page.items()).extracting(GroupMemberDto::memberId).containsExactly("bob", "carol");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldReturnTheIdsOfAllTheMembersOfOneType() {
    // given
    service.createGroup(new GroupDto("devs", "Devs", null));
    mappingRules.upsert(new MappingRuleDto("mr", "groups", "devs", "Devs"));
    service.addMember("devs", EntityType.MAPPING_RULE, "mr");
    service.addMember("devs", EntityType.USER, "alice");

    // when / then
    assertThat(service.getMemberIds("devs", EntityType.MAPPING_RULE)).containsExactly("mr");
    assertThatThrownBy(() -> service.getMemberIds("ghost", EntityType.MAPPING_RULE))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldListTheFirstPageOfTheDefaultSizeWhenNoPageIsRequested() {
    // given
    for (int i = 0; i <= SearchQueryPage.DEFAULT_LIMIT; i++) {
      service.createGroup(new GroupDto("group-" + i, "Group " + i, null));
    }

    // when
    final var page = service.getGroups(new SearchQueryRequest());

    // then
    assertThat(page.items()).hasSize(SearchQueryPage.DEFAULT_LIMIT);
    assertThat(page.items()).first().extracting(GroupDto::groupId).isEqualTo("group-0");
    assertThat(page.page().totalItems()).isEqualTo(SearchQueryPage.DEFAULT_LIMIT + 1);
  }

  @Test
  void shouldAnswerNotFoundForAGroupThatDoesNotExist() {
    assertThatThrownBy(() -> service.getGroup("ghost"))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
    assertThatThrownBy(() -> service.addMember("ghost", EntityType.USER, "alice"))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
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

  private List<GroupMemberDto> membersOf(final String groupId) {
    return Stream.of(EntityType.values())
        .flatMap(
            type ->
                service
                    .getMembers(groupId, type, new SearchQueryRequest(new SearchQueryPage(0, 100)))
                    .items()
                    .stream())
        .sorted(
            Comparator.comparing(GroupMemberDto::memberId)
                .thenComparing(GroupMemberDto::memberType))
        .toList();
  }
}
