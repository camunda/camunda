/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.service.DefinitionService.TENANT_NOT_DEFINED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.DefinitionType;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionKeyResponseDto;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionResponseDto;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.optimize.service.collection.CollectionScopeService;
import io.camunda.optimize.service.security.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DefinitionRestServiceKeysTest {

  private static final String USER_ID = "user";

  private final DefinitionService definitionService = mock(DefinitionService.class);
  private final SessionService sessionService = mock(SessionService.class);
  private final HttpServletRequest request = mock(HttpServletRequest.class);
  private final DefinitionRestService underTest =
      new DefinitionRestService(
          definitionService, mock(CollectionScopeService.class), sessionService);

  private final DefinitionResponseDto agentic = definition("agentic");
  private final DefinitionResponseDto plain = definition("plain");

  @BeforeEach
  void setUp() {
    when(sessionService.getRequestUserOrFailNotAuthorized(request)).thenReturn(USER_ID);
    when(definitionService.getFullyImportedDefinitions(any(DefinitionType.class), any()))
        .thenReturn(List.of(agentic, plain));
    when(definitionService.filterProcessDefinitionsWithAgents(List.of(agentic, plain)))
        .thenReturn(List.of(agentic));
  }

  @Test
  void shouldReturnOnlyProcessesWithAgentsWhenAsked() {
    // when
    final List<DefinitionKeyResponseDto> keys =
        underTest.getDefinitionKeys(DefinitionType.PROCESS, null, true, request);

    // then
    assertThat(keys).extracting(DefinitionKeyResponseDto::getKey).containsExactly("agentic");
  }

  @Test
  void shouldReturnEveryProcessWithoutTheParameter() {
    // when
    final List<DefinitionKeyResponseDto> keys =
        underTest.getDefinitionKeys(DefinitionType.PROCESS, null, false, request);

    // then
    assertThat(keys)
        .extracting(DefinitionKeyResponseDto::getKey)
        .containsExactly("agentic", "plain");
    verify(definitionService, never()).filterProcessDefinitionsWithAgents(any());
  }

  @Test
  void shouldIgnoreTheParameterForDecisions() {
    // when
    final List<DefinitionKeyResponseDto> keys =
        underTest.getDefinitionKeys(DefinitionType.DECISION, null, true, request);

    // then
    assertThat(keys).hasSize(2);
    verify(definitionService, never()).filterProcessDefinitionsWithAgents(any());
  }

  private static DefinitionResponseDto definition(final String key) {
    return new DefinitionResponseDto(
        key, key, DefinitionType.PROCESS, List.of(TENANT_NOT_DEFINED), "engine");
  }
}
