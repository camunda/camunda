/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.dto.optimize.access.TenantMemberDto;
import io.camunda.optimize.rest.providers.JsonExceptionMapper;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.optimize.service.security.access.TenantAdminService;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TenantAdminRestServiceTest {

  private final TenantAdminService service = mock(TenantAdminService.class);
  private final RoleAdminService roleService = mock(RoleAdminService.class);
  private final MappingRuleAdminService mappingRuleService = mock(MappingRuleAdminService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(
              new TenantAdminRestService(service, roleService, mappingRuleService))
          .setControllerAdvice(new JsonExceptionMapper())
          .build();

  @Test
  void shouldAddTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/tenants/finance/users/alice@example.com"))
        .andExpect(status().isNoContent());
    verify(service).addMember("finance", EntityType.USER, "alice@example.com");
  }

  @Test
  void shouldRemoveTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/tenants/finance/groups/ops")).andExpect(status().isNoContent());
    verify(service).removeMember("finance", EntityType.GROUP, "ops");
  }

  @Test
  void shouldSearchThePageOfTenantsGivenInTheBody() throws Exception {
    // given
    when(service.getTenants(new SearchQueryRequest(new SearchQueryPage(20, 10))))
        .thenReturn(new SearchQueryResult<>(List.of(), 25L));

    // when / then
    mvc.perform(
            post("/api/admin/tenants/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":20,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.page.totalItems").value(25));
  }

  @Test
  void shouldReturnTheRolesOfTheTenantInFull() throws Exception {
    // given
    when(service.getMemberIds("finance", EntityType.ROLE)).thenReturn(List.of("auditors"));
    when(roleService.getRoles(List.of("auditors"), new SearchQueryRequest()))
        .thenReturn(
            new SearchQueryResult<>(List.of(new RoleDto("auditors", "Auditors", null)), 1L));

    // when / then
    mvc.perform(
            post("/api/admin/tenants/finance/roles/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].name").value("Auditors"))
        .andExpect(jsonPath("$.page.totalItems").value(1));
  }

  @Test
  void shouldSearchThePageOfMembersOfTheTypeInThePath() throws Exception {
    // given
    when(service.getMembers(
            "finance", EntityType.USER, new SearchQueryRequest(new SearchQueryPage(0, 10))))
        .thenReturn(
            new SearchQueryResult<>(List.of(new TenantMemberDto(EntityType.USER, "alice")), 1L));

    // when / then
    mvc.perform(
            post("/api/admin/tenants/finance/users/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":0,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].username").value("alice"))
        .andExpect(jsonPath("$.items[0].memberType").doesNotExist())
        .andExpect(jsonPath("$.page.totalItems").value(1));
  }

  @Test
  void shouldNotRouteAnUnknownMemberType() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/tenants/finance/USER/alice")).andExpect(status().isNotFound());
    verifyNoInteractions(service);
  }

  @Test
  void shouldUpdateTheTenantOfThePath() throws Exception {
    // given
    when(service.updateTenant(new TenantDto("finance", "Finance EU", null)))
        .thenReturn(new TenantDto("finance", "Finance EU", null));

    // when / then
    mvc.perform(
            put("/api/admin/tenants/finance")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Finance EU\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tenantId").value("finance"));
    verify(service).updateTenant(new TenantDto("finance", "Finance EU", null));
  }
}
