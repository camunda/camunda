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
  private final InMemoryAccessStore.InMemoryTenants tenants =
      new InMemoryAccessStore.InMemoryTenants();
  private final TenantAdminService service =
      new TenantAdminService(
          tenants,
          new AccessStoreValidation(
              new CamundaSecurityLibraryProperties(),
              roles,
              new InMemoryAccessStore.InMemoryGroups(),
              new InMemoryAccessStore.InMemoryMappingRules()));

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

    // when
    service.addMember("finance", EntityType.USER, "alice");
    service.addMember("finance", EntityType.ROLE, "ops");
    service.removeMember("finance", EntityType.USER, "alice");

    // then
    assertThat(tenants.getMembers("finance"))
        .containsExactly(new TenantMemberDto(EntityType.ROLE, "ops"));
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
    assertThatThrownBy(() -> service.getMembers("hr", new PaginationRequestDto()))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.addMember("finance", EntityType.UNSPECIFIED, "alice"))
        .isInstanceOf(BadRequestException.class);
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
