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
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.providers.JsonExceptionMapper;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RoleAdminRestServiceTest {

  private final RoleAdminService service = mock(RoleAdminService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(
              new RoleAdminRestService(service, mock(MappingRuleAdminService.class)))
          .setControllerAdvice(new JsonExceptionMapper())
          .build();

  @Test
  void shouldAddTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/roles/ops/users/alice@example.com"))
        .andExpect(status().isNoContent());
    verify(service).addMember("ops", EntityType.USER, "alice@example.com");
  }

  @Test
  void shouldRemoveTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/roles/ops/groups/finance")).andExpect(status().isNoContent());
    verify(service).removeMember("ops", EntityType.GROUP, "finance");
  }

  @Test
  void shouldSearchThePageOfRolesGivenInTheBody() throws Exception {
    // given
    when(service.getRoles(new SearchQueryRequest(new SearchQueryPage(20, 10))))
        .thenReturn(new SearchQueryResult<>(List.of(), 25L));

    // when / then
    mvc.perform(
            post("/api/admin/roles/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":20,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.page.totalItems").value(25));
  }

  @Test
  void shouldSearchThePageOfMembersOfTheTypeInThePath() throws Exception {
    // given
    when(service.getMembers(
            "ops", EntityType.USER, new SearchQueryRequest(new SearchQueryPage(0, 10))))
        .thenReturn(
            new SearchQueryResult<>(List.of(new RoleMemberDto(EntityType.USER, "alice")), 1L));

    // when / then
    mvc.perform(
            post("/api/admin/roles/ops/users/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":0,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].username").value("alice"))
        .andExpect(jsonPath("$.items[0].memberType").doesNotExist())
        .andExpect(jsonPath("$.page.totalItems").value(1));
  }

  @Test
  void shouldNotRouteAMemberTypeRolesDoNotHave() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/roles/ops/roles/admin")).andExpect(status().isNotFound());
    verifyNoInteractions(service);
  }

  @Test
  void shouldUpdateTheRoleOfThePath() throws Exception {
    // given
    when(service.updateRole(new RoleDto("ops", "Operations", null)))
        .thenReturn(new RoleDto("ops", "Operations", null));

    // when / then
    mvc.perform(
            put("/api/admin/roles/ops")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Operations\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roleId").value("ops"));
    verify(service).updateRole(new RoleDto("ops", "Operations", null));
  }
}
