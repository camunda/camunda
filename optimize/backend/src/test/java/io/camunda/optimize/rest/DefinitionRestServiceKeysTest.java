/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.service.DefinitionService.TENANT_NOT_DEFINED;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.dto.optimize.DefinitionType;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionResponseDto;
import io.camunda.optimize.rest.converters.StringToDefinitionTypeConverter;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.optimize.service.collection.CollectionScopeService;
import io.camunda.optimize.service.security.SessionService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Hub's agents page calls {@code GET /api/definition/process/keys?onlyWithAgents=true} for its
 * process dropdown, so these tests send real HTTP requests to pin the parameter name and its
 * default.
 */
class DefinitionRestServiceKeysTest {

  private static final String KEYS_PATH = "/api/definition/{type}/keys";

  private final DefinitionService definitionService = mock(DefinitionService.class);
  private final SessionService sessionService = mock(SessionService.class);
  private final MockMvc mvc = mockMvc();

  private final DefinitionResponseDto agentic = definition("agentic");
  private final DefinitionResponseDto plain = definition("plain");

  @BeforeEach
  void setUp() {
    when(sessionService.getRequestUserOrFailNotAuthorized(any())).thenReturn("user");
    when(definitionService.getFullyImportedDefinitions(any(DefinitionType.class), any()))
        .thenReturn(List.of(agentic, plain));
    when(definitionService.filterProcessDefinitionsWithAgents(List.of(agentic, plain)))
        .thenReturn(List.of(agentic));
  }

  @Test
  void shouldReturnOnlyProcessesWithAgentsWhenAsked() throws Exception {
    // when
    mvc.perform(get(KEYS_PATH, "process").param("onlyWithAgents", "true"))
        // then
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].key").value("agentic"));
  }

  @Test
  void shouldReturnEveryProcessWithoutTheParameter() throws Exception {
    // when
    mvc.perform(get(KEYS_PATH, "process"))
        // then
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].key").value("agentic"))
        .andExpect(jsonPath("$[1].key").value("plain"));
    verify(definitionService, never()).filterProcessDefinitionsWithAgents(any());
  }

  @Test
  void shouldIgnoreTheParameterForDecisions() throws Exception {
    // when
    mvc.perform(get(KEYS_PATH, "decision").param("onlyWithAgents", "true"))
        // then
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].key").value("agentic"))
        .andExpect(jsonPath("$[1].key").value("plain"));
    verify(definitionService, never()).filterProcessDefinitionsWithAgents(any());
  }

  private MockMvc mockMvc() {
    final DefaultFormattingConversionService conversionService =
        new DefaultFormattingConversionService();
    conversionService.addConverter(new StringToDefinitionTypeConverter());
    return MockMvcBuilders.standaloneSetup(
            new DefinitionRestService(
                definitionService, mock(CollectionScopeService.class), sessionService))
        .setConversionService(conversionService)
        .build();
  }

  private static DefinitionResponseDto definition(final String key) {
    return new DefinitionResponseDto(
        key, key, DefinitionType.PROCESS, List.of(TENANT_NOT_DEFINED), "engine");
  }
}
