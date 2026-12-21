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
import io.camunda.optimize.dto.optimize.query.sorting.SortOrder;
import io.camunda.optimize.dto.optimize.rest.Page;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.providers.JsonExceptionMapper;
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
      MockMvcBuilders.standaloneSetup(new RoleAdminRestService(service))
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
    when(service.getRoles(new PaginationRequestDto(10, 20)))
        .thenReturn(new Page<>(20, 10, 25L, "roleId", SortOrder.ASC, List.of()));

    // when / then
    mvc.perform(
            post("/api/admin/roles/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"offset\":20,\"limit\":10}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offset").value(20))
        .andExpect(jsonPath("$.limit").value(10))
        .andExpect(jsonPath("$.total").value(25));
  }

  @Test
  void shouldSearchThePageOfMembersOfTheTypeInThePath() throws Exception {
    // given
    when(service.getMembers("ops", EntityType.USER, new PaginationRequestDto(10, 0)))
        .thenReturn(
            new Page<>(
                0,
                10,
                1L,
                "memberId",
                SortOrder.ASC,
                List.of(new RoleMemberDto(EntityType.USER, "alice"))));

    // when / then
    mvc.perform(
            post("/api/admin/roles/ops/users/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"limit\":10,\"offset\":0}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results[0].memberId").value("alice"))
        .andExpect(jsonPath("$.total").value(1));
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
