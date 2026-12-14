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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.rest.providers.JsonExceptionMapper;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.security.api.model.authz.EntityType;
import org.junit.jupiter.api.Test;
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
    mvc.perform(put("/api/admin/roles/ops/USER/alice@example.com"))
        .andExpect(status().isNoContent());
    verify(service).addMember("ops", EntityType.USER, "alice@example.com");
  }

  @Test
  void shouldRemoveTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/roles/ops/GROUP/finance")).andExpect(status().isNoContent());
    verify(service).removeMember("ops", EntityType.GROUP, "finance");
  }

  @Test
  void shouldAnswerAnUnknownMemberTypeWith400() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/roles/ops/INVALID/alice")).andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }
}
