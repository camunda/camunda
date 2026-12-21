/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.query.sorting.SortOrder;
import io.camunda.optimize.dto.optimize.rest.Page;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.rest.providers.JsonExceptionMapper;
import io.camunda.optimize.rest.providers.OptimizeExceptionMapper;
import io.camunda.optimize.service.LocalizationService;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MappingRuleAdminRestServiceTest {

  private static final MappingRuleDto RULE =
      new MappingRuleDto("finance-rule", "department", "finance", "Finance");
  private static final String RULE_JSON =
      "{\"mappingRuleId\":\"finance-rule\",\"claimName\":\"department\","
          + "\"claimValue\":\"finance\",\"name\":\"Finance\"}";

  private final MappingRuleAdminService service = mock(MappingRuleAdminService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new MappingRuleAdminRestService(service))
          .setControllerAdvice(new JsonExceptionMapper(), conflictMapper())
          .build();

  @Test
  void shouldCreateTheMappingRuleGivenInTheBodyWith201() throws Exception {
    // given
    when(service.createMappingRule(RULE)).thenReturn(RULE);

    // when / then
    create().andExpect(status().isCreated()).andExpect(jsonPath("$.claimValue").value("finance"));
    verify(service).createMappingRule(RULE);
  }

  @Test
  void shouldAnswerAnInvalidMappingRuleWith400() throws Exception {
    // given
    when(service.createMappingRule(any())).thenThrow(new BadRequestException("invalid"));

    // when / then
    create().andExpect(status().isBadRequest());
  }

  @Test
  void shouldAnswerAnExistingMappingRuleWith409() throws Exception {
    // given
    when(service.createMappingRule(any()))
        .thenThrow(new OptimizeConflictException("already exists"));

    // when / then
    create().andExpect(status().isConflict());
  }

  @Test
  void shouldAnswerADeletedMappingRuleWith204() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/mapping-rules/finance-rule")).andExpect(status().isNoContent());
    verify(service).deleteMappingRule("finance-rule");
  }

  @Test
  void shouldAnswerAnUnknownMappingRuleWith404() throws Exception {
    // given
    doThrow(new NotFoundException("does not exist")).when(service).deleteMappingRule("unknown");

    // when / then
    mvc.perform(delete("/api/admin/mapping-rules/unknown")).andExpect(status().isNotFound());
  }

  @Test
  void shouldSearchThePageOfMappingRulesGivenInTheBody() throws Exception {
    // given
    when(service.getMappingRules(new PaginationRequestDto(10, 20)))
        .thenReturn(new Page<>(20, 10, 25L, "mappingRuleId", SortOrder.ASC, List.of(RULE)));

    // when / then
    mvc.perform(
            post("/api/admin/mapping-rules/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"offset\":20,\"limit\":10}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offset").value(20))
        .andExpect(jsonPath("$.total").value(25))
        .andExpect(jsonPath("$.results[0].mappingRuleId").value("finance-rule"));
  }

  private static OptimizeExceptionMapper conflictMapper() {
    final OptimizeExceptionMapper mapper = new OptimizeExceptionMapper();
    ReflectionTestUtils.setField(mapper, "localizationService", mock(LocalizationService.class));
    return mapper;
  }

  private ResultActions create() throws Exception {
    return mvc.perform(
        post("/api/admin/mapping-rules")
            .contentType(MediaType.APPLICATION_JSON)
            .content(RULE_JSON));
  }

  @Test
  void shouldUpdateTheMappingRuleOfThePath() throws Exception {
    // given
    when(service.updateMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops")))
        .thenReturn(new MappingRuleDto("mr", "groups", "ops", "Ops"));

    // when / then
    mvc.perform(
            put("/api/admin/mapping-rules/mr")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"claimName\":\"groups\",\"claimValue\":\"ops\",\"name\":\"Ops\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mappingRuleId").value("mr"));
    verify(service).updateMappingRule(new MappingRuleDto("mr", "groups", "ops", "Ops"));
  }
}
