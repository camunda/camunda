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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.AuthorizationSearchRequest;
import io.camunda.optimize.dto.optimize.query.sorting.SortOrder;
import io.camunda.optimize.dto.optimize.rest.Page;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.providers.JsonExceptionMapper;
import io.camunda.optimize.service.security.access.AuthorizationAdminService;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AuthorizationAdminRestServiceTest {

  private final AuthorizationAdminService service = mock(AuthorizationAdminService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new AuthorizationAdminRestService(service))
          .setControllerAdvice(new JsonExceptionMapper())
          .build();

  @Test
  void shouldGrantFromTheBodyAndReturnTheGrantWithItsId() throws Exception {
    // given an owner id that could not be written in a path
    final var grant =
        new AuthorizationDto(
            "7f1c",
            AuthorizationOwnerType.GROUP,
            "/finance/admins",
            AuthorizationResourceType.COMPONENT,
            "optimize",
            Set.of(PermissionType.ACCESS));
    when(service.grant(AuthorizationOwnerType.GROUP, "/finance/admins", "optimize"))
        .thenReturn(grant);

    // when / then
    mvc.perform(
            post("/api/admin/authorizations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerType\":\"GROUP\",\"ownerId\":\"/finance/admins\","
                        + "\"component\":\"optimize\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("7f1c"));
  }

  @Test
  void shouldAnswerAnUnknownOwnerTypeWith400() throws Exception {
    // when / then
    mvc.perform(
            post("/api/admin/authorizations")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerType\":\"INVALID\",\"ownerId\":\"alice\",\"component\":\"optimize\"}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }

  @Test
  void shouldSearchByTheFiltersInTheBodyAndWrapTheResultInItems() throws Exception {
    // given
    final var grant =
        new AuthorizationDto(
            "7f1c",
            AuthorizationOwnerType.ROLE,
            "admin",
            AuthorizationResourceType.COMPONENT,
            "optimize",
            Set.of(PermissionType.ACCESS));
    when(service.search(
            new AuthorizationSearchRequest(
                AuthorizationOwnerType.ROLE, "admin", List.of("optimize")),
            new PaginationRequestDto()))
        .thenReturn(new Page<>(0, 20, 1L, "id", SortOrder.ASC, List.of(grant)));

    // when / then
    mvc.perform(
            post("/api/admin/authorizations/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerType\":\"ROLE\",\"ownerId\":\"admin\","
                        + "\"resourceIds\":[\"optimize\"]}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results[0].id").value("7f1c"))
        .andExpect(jsonPath("$.total").value(1));
  }

  @Test
  void shouldSearchThePageGivenInTheQuery() throws Exception {
    // given
    when(service.search(null, new PaginationRequestDto(10, 20)))
        .thenReturn(new Page<>(20, 10, 25L, "id", SortOrder.ASC, List.of()));

    // when / then
    mvc.perform(post("/api/admin/authorizations/search").param("offset", "20").param("limit", "10"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offset").value(20))
        .andExpect(jsonPath("$.limit").value(10))
        .andExpect(jsonPath("$.total").value(25));
  }

  @Test
  void shouldRevokeById() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/authorizations/7f1c")).andExpect(status().isNoContent());
    verify(service).revoke("7f1c");
  }
}
