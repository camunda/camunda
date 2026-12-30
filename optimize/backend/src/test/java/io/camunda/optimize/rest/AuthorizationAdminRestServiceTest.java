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
import io.camunda.optimize.dto.optimize.access.AuthorizationFilter;
import io.camunda.optimize.dto.optimize.access.AuthorizationSearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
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
            new AuthorizationSearchQueryRequest(
                new AuthorizationFilter(AuthorizationOwnerType.ROLE, "admin", List.of("optimize")),
                null)))
        .thenReturn(new SearchQueryResult<>(List.of(grant), 1L));

    // when / then
    mvc.perform(
            post("/api/admin/authorizations/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"filter\":{\"ownerType\":\"ROLE\",\"ownerId\":\"admin\","
                        + "\"resourceIds\":[\"optimize\"]}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").value("7f1c"))
        .andExpect(jsonPath("$.page.totalItems").value(1));
  }

  @Test
  void shouldSearchThePageGivenInTheBody() throws Exception {
    // given
    when(service.search(new AuthorizationSearchQueryRequest(null, new SearchQueryPage(20, 10))))
        .thenReturn(new SearchQueryResult<>(List.of(), 25L));

    // when / then
    mvc.perform(
            post("/api/admin/authorizations/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":20,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.page.totalItems").value(25));
  }

  @Test
  void shouldRevokeById() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/authorizations/7f1c")).andExpect(status().isNoContent());
    verify(service).revoke("7f1c");
  }
}
