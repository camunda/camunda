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
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import org.junit.jupiter.api.Test;

class TenantAdminServiceTest {

  private final InMemoryAccessStore.InMemoryRoles roles = new InMemoryAccessStore.InMemoryRoles();
  private final InMemoryAccessStore.InMemoryGroups groups =
      new InMemoryAccessStore.InMemoryGroups();
  private final InMemoryAccessStore.InMemoryMappingRules mappingRules =
      new InMemoryAccessStore.InMemoryMappingRules();
  private final InMemoryAccessStore.InMemoryTenants tenants =
      new InMemoryAccessStore.InMemoryTenants();
  private final TenantAdminService service =
      new TenantAdminService(
          tenants,
          new AccessStoreValidation(
              new CamundaSecurityLibraryProperties(), roles, groups, mappingRules));

  @Test
  void shouldRejectCreatingATenantThatAlreadyExists() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));

    // when / then
    assertThatThrownBy(() -> service.createTenant(new TenantDto("finance", "Other", null)))
        .isInstanceOf(OptimizeConflictException.class);
  }

  @Test
  void shouldNotInheritTheMembersOfADeletedTenantWithTheSameId() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));
    service.addMember("finance", EntityType.USER, "alice");
    service.deleteTenant("finance");

    // when
    service.createTenant(new TenantDto("finance", "Finance", null));

    // then
    assertThat(tenants.getMembers("finance")).isEmpty();
  }

  @Test
  void shouldAddAndRemoveMembersOfEveryType() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));
    roles.upsert(new RoleDto("ops", "Ops", null));
    groups.upsert(new GroupDto("devs", "Devs", null));
    mappingRules.upsert(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // when
    service.addMember("finance", EntityType.USER, "alice");
    service.addMember("finance", EntityType.CLIENT, "reporter");
    service.addMember("finance", EntityType.GROUP, "devs");
    service.addMember("finance", EntityType.ROLE, "ops");
    service.addMember("finance", EntityType.MAPPING_RULE, "mr");
    service.removeMember("finance", EntityType.USER, "alice");

    // then
    assertThat(tenants.getMembers("finance"))
        .containsExactlyInAnyOrder(
            new TenantMemberDto(EntityType.CLIENT, "reporter"),
            new TenantMemberDto(EntityType.GROUP, "devs"),
            new TenantMemberDto(EntityType.ROLE, "ops"),
            new TenantMemberDto(EntityType.MAPPING_RULE, "mr"));
  }

  @Test
  void shouldRejectAPageThatEndsPastTheResultWindow() {
    // when / then
    assertThatThrownBy(() -> service.getTenants(new PaginationRequestDto(2, 9_999)))
        .isInstanceOf(BadRequestException.class);
    assertThat(service.getTenants(new PaginationRequestDto(1, 9_999)).getResults()).isEmpty();
  }

  @Test
  void shouldRemoveAMemberWhoseIdTheIdPatternNoLongerAllows() {
    // given a member stored before the id pattern was tightened
    service.createTenant(new TenantDto("finance", "Finance", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.USER, "a/b"));

    // when
    service.removeMember("finance", EntityType.USER, "a/b");

    // then
    assertThat(tenants.getMembers("finance")).isEmpty();
  }

  @Test
  void shouldRejectAddingARoleThatDoesNotExist() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));

    // when / then
    assertThatThrownBy(() -> service.addMember("finance", EntityType.ROLE, "ops"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldRejectAddingAMemberTwiceAndRemovingOneThatIsNotThere() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));
    service.addMember("finance", EntityType.USER, "alice");

    // when / then
    assertThatThrownBy(() -> service.addMember("finance", EntityType.USER, "alice"))
        .isInstanceOf(OptimizeConflictException.class);
    assertThatThrownBy(() -> service.removeMember("finance", EntityType.USER, "bob"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldAnswerNotFoundForMembersOfAMissingTenantAndRejectAWrongMemberType() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));

    // when / then
    assertThatThrownBy(
            () -> service.getMembers("hr", EntityType.CLIENT, new PaginationRequestDto()))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.addMember("finance", EntityType.UNSPECIFIED, "alice"))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldUpdateTheNameAndDescriptionAndKeepTheMembers() {
    // given
    service.createTenant(new TenantDto("finance", "Finance", null));
    service.addMember("finance", EntityType.USER, "alice");

    // when
    final var updated = service.updateTenant(new TenantDto("finance", "Finance EU", "Europe"));

    // then
    assertThat(updated).isEqualTo(new TenantDto("finance", "Finance EU", "Europe"));
    assertThat(service.getTenant("finance")).isEqualTo(updated);
    assertThat(tenants.getMembers("finance"))
        .containsExactly(new TenantMemberDto(EntityType.USER, "alice"));
    assertThatThrownBy(() -> service.updateTenant(new TenantDto("hr", "HR", null)))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void shouldReturnTheRequestedPageOfTenantsWithTheTotalOfAllTenants() {
    // given
    service.createTenant(new TenantDto("a", "A", null));
    service.createTenant(new TenantDto("b", "B", null));
    service.createTenant(new TenantDto("c", "C", null));

    // when
    final var page = service.getTenants(new PaginationRequestDto(1, 1));

    // then
    assertThat(page.getTotal()).isEqualTo(3);
    assertThat(page.getResults()).extracting(TenantDto::tenantId).containsExactly("b");
  }
}
