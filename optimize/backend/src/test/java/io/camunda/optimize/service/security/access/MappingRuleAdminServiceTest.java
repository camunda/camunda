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
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.List;
import org.junit.jupiter.api.Test;

class MappingRuleAdminServiceTest {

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
  private final MappingRuleAdminService service =
      new MappingRuleAdminService(
          mappingRules, roles, groups, tenants, authorizationService, validation);

  @Test
  void shouldReturnOnePageOfOnlyTheMappingRulesWithTheGivenIds() {
    // given
    final MappingRuleDto ops = new MappingRuleDto("mr-ops", "groups", "ops", "Ops");
    service.createMappingRule(new MappingRuleDto("mr-dev", "groups", "dev", "Dev"));
    service.createMappingRule(ops);
    service.createMappingRule(new MappingRuleDto("mr-qa", "groups", "qa", "QA"));

    // when
    final var page =
        service.getMappingRules(
            List.of("mr-qa", "mr-ops", "mr-gone"),
            new SearchQueryRequest(new SearchQueryPage(0, 1)));

    // then
    assertThat(page.items()).containsExactly(ops);
    assertThat(page.page().totalItems()).isEqualTo(2);
  }

  @Test
  void shouldRejectCreatingAMappingRuleTwice() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // then
    assertThatThrownBy(
            () -> service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops")))
        .isInstanceOf(OptimizeConflictException.class);
  }

  @Test
  void shouldRejectAMappingRuleForAClaimThatAnotherMappingRuleAlreadyMatches() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // then
    assertThatThrownBy(
            () -> service.createMappingRule(new MappingRuleDto("mr2", "groups", "ops", "Ops 2")))
        .isInstanceOf(OptimizeConflictException.class);
    assertThat(mappingRules.get("mr2")).isEmpty();
  }

  @Test
  void shouldUpdateAMappingRuleKeepingOrChangingItsClaim() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // when the claim stays the same
    service.updateMappingRule(new MappingRuleDto("mr", "groups", "ops", "Operations"));

    // then
    assertThat(service.getMappingRule("mr"))
        .isEqualTo(new MappingRuleDto("mr", "groups", "ops", "Operations"));

    // when the claim changes
    service.updateMappingRule(new MappingRuleDto("mr", "roles", "sre", "SRE"));

    // then
    assertThat(service.getMappingRule("mr"))
        .isEqualTo(new MappingRuleDto("mr", "roles", "sre", "SRE"));
  }

  @Test
  void shouldRejectUpdatingAMappingRuleToAClaimAnotherMappingRuleMatches() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
    service.createMappingRule(new MappingRuleDto("mr2", "groups", "devs", "Devs"));

    // then
    assertThatThrownBy(
            () -> service.updateMappingRule(new MappingRuleDto("mr2", "groups", "ops", "Ops")))
        .isInstanceOf(OptimizeConflictException.class);
    assertThat(service.getMappingRule("mr2"))
        .isEqualTo(new MappingRuleDto("mr2", "groups", "devs", "Devs"));
  }

  @Test
  void shouldNotInheritTheGrantsLeftBehindByADeletedMappingRuleWithTheSameId() {
    // given a grant that outlived its mapping rule, as a grant racing its deletion can
    grantRootAdmin();
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
    authorizationService.grant(AuthorizationOwnerType.MAPPING_RULE, "mr", "optimize-admin");
    mappingRules.delete("mr");

    // when
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
  }

  @Test
  void shouldNotInheritTheMembershipsLeftBehindByADeletedMappingRuleWithTheSameId() {
    // given memberships that outlived their mapping rule, as ones racing its deletion can
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.MAPPING_RULE, "mr"));
    groups.upsert(new GroupDto("devs", "Devs", null));
    groups.addMember("devs", new GroupMemberDto(EntityType.MAPPING_RULE, "mr"));
    tenants.upsert(new TenantDto("finance", "Finance", null));
    tenants.addMember("finance", new TenantMemberDto(EntityType.MAPPING_RULE, "mr"));
    mappingRules.delete("mr");

    // when
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // then
    assertThat(roles.getMembers("ops")).isEmpty();
    assertThat(groups.getMembers("devs")).isEmpty();
    assertThat(tenants.getMembers("finance")).isEmpty();
  }

  @Test
  void shouldKeepTheGrantsOfAnExistingMappingRuleWhenCreatingItAgain() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
    authorizationService.grant(AuthorizationOwnerType.MAPPING_RULE, "mr", "optimize");

    // when
    assertThatThrownBy(
            () -> service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops")))
        .isInstanceOf(OptimizeConflictException.class);

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("mr");
  }

  @Test
  void shouldRejectABlankClaim() {
    assertThatThrownBy(() -> service.createMappingRule(new MappingRuleDto("mr", " ", "ops", "Ops")))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void shouldRejectAMappingRuleWithoutAName() {
    assertThatThrownBy(
            () -> service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", " ")))
        .isInstanceOf(BadRequestException.class);
    assertThat(mappingRules.get("mr")).isEmpty();
  }

  @Test
  void shouldDeleteAMappingRuleWithEverythingItHolds() {
    // given
    grantRootAdmin();
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
    authorizationService.grant(AuthorizationOwnerType.MAPPING_RULE, "mr", "optimize");
    roles.upsert(new RoleDto("ops", "Ops", null));
    roles.addMember("ops", new RoleMemberDto(EntityType.MAPPING_RULE, "mr"));
    groups.upsert(new GroupDto("devs", "Devs", null));
    groups.addMember("devs", new GroupMemberDto(EntityType.MAPPING_RULE, "mr"));

    // when
    service.deleteMappingRule("mr");

    // then
    assertThat(mappingRules.get("mr")).isEmpty();
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("root");
    assertThat(roles.getMembers("ops")).isEmpty();
    assertThat(groups.getMembers("devs")).isEmpty();
  }

  @Test
  void shouldCreateAMappingRuleAndReadItBack() {
    // when
    final var created = service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // then
    assertThat(service.getMappingRule("mr")).isEqualTo(created);
    assertThat(service.getMappingRules(new SearchQueryRequest(new SearchQueryPage(0, 100))).items())
        .containsExactly(created);
  }

  @Test
  void shouldReturnTheRequestedPageOfMappingRulesWithTheTotalOfAllOfThem() {
    // given
    service.createMappingRule(new MappingRuleDto("c", "groups", "c", "C"));
    service.createMappingRule(new MappingRuleDto("a", "groups", "a", "A"));
    service.createMappingRule(new MappingRuleDto("b", "groups", "b", "B"));

    // when
    final var page = service.getMappingRules(new SearchQueryRequest(new SearchQueryPage(1, 1)));

    // then
    assertThat(page.items()).extracting(MappingRuleDto::mappingRuleId).containsExactly("b");
    assertThat(page.page().totalItems()).isEqualTo(3);
  }

  @Test
  void shouldListTheFirstPageOfTheDefaultSizeWhenNoPageIsRequested() {
    // given
    for (int i = 0; i <= SearchQueryPage.DEFAULT_LIMIT; i++) {
      service.createMappingRule(
          new MappingRuleDto("rule-" + i, "groups", "value-" + i, "Rule " + i));
    }

    // when
    final var page = service.getMappingRules(new SearchQueryRequest());

    // then
    assertThat(page.items()).hasSize(SearchQueryPage.DEFAULT_LIMIT);
    assertThat(page.items()).first().extracting(MappingRuleDto::mappingRuleId).isEqualTo("rule-0");
    assertThat(page.page().totalItems()).isEqualTo(SearchQueryPage.DEFAULT_LIMIT + 1);
  }

  @Test
  void shouldAnswerNotFoundForAMappingRuleThatDoesNotExist() {
    assertThatThrownBy(() -> service.getMappingRule("ghost"))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
    assertThatThrownBy(() -> service.deleteMappingRule("ghost"))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
  }

  @Test
  void shouldAnswerNotFoundForUpdatingAMissingMappingRuleToAClaimInUse() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // when / then
    assertThatThrownBy(
            () -> service.updateMappingRule(new MappingRuleDto("ghost", "groups", "ops", "Ghost")))
        .isInstanceOf(io.camunda.optimize.rest.exceptions.NotFoundException.class);
  }

  @Test
  void shouldDeleteTheMappingRuleTogetherWithItsAuthorizations() {
    // given
    service.createMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
    authorizationService.grant(AuthorizationOwnerType.MAPPING_RULE, "mr", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.USER, "alice", "optimize-admin");
    authorizationService.grant(AuthorizationOwnerType.USER, "alice", "optimize");

    // when
    service.deleteMappingRule("mr");

    // then
    assertThat(authorizations.getAll()).extracting("ownerId").containsOnly("alice");
  }

  @Test
  void shouldRejectAnIdThatCannotBeAddressedInAPath() {
    assertThatThrownBy(
            () -> service.createMappingRule(new MappingRuleDto("ops/team", "groups", "ops", "Ops")))
        .isInstanceOf(BadRequestException.class);
  }

  /** Somebody who holds both, so that removing what a test removes never leaves nobody. */
  private void grantRootAdmin() {
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize");
    authorizationService.grant(AuthorizationOwnerType.USER, "root", "optimize-admin");
  }
}
