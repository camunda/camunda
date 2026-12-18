/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.definition;

import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_DATA_SOURCE;
import static io.camunda.optimize.service.util.importing.ZeebeConstants.ZEEBE_DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.DefinitionType;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.TenantDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionResponseDto;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.writer.AgentDefinitionWriter;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.util.tenant.CamundaCCSMTenantAuthorizationService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The process dropdown of the Hub agents page lists the processes the user may see that have an
 * agent ({@code GET /api/definition/process/keys?onlyWithAgents=true}).
 */
class ProcessDefinitionsWithAgentsIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final String USER_ID = "testUser";

  @BeforeEach
  void enablePhase2() {
    setAgenticPhase2Enabled(true);
  }

  @AfterEach
  void disablePhase2() {
    setAgenticPhase2Enabled(false);
  }

  @Test
  void shouldOnlyKeepProcessesWithAnAgentWhetherOrNotItRan() {
    // given a process with an agent that never ran, and a process without an agent
    final String agenticKey = uniqueKey();
    final String plainKey = uniqueKey();
    persistProcessDefinition(agenticKey, ZEEBE_DEFAULT_TENANT_ID);
    persistAgentDefinition(agenticKey, ZEEBE_DEFAULT_TENANT_ID);
    persistProcessDefinition(plainKey, ZEEBE_DEFAULT_TENANT_ID);

    // when
    final List<DefinitionResponseDto> processes = processesWithAgents(USER_ID);

    // then
    assertThat(processes).extracting(DefinitionResponseDto::getKey).containsExactly(agenticKey);
  }

  @Test
  void shouldDropProcessesWhoseAgentIsOnlyOnATenantTheUserMayNotSee() {
    // given a process on two tenants, with its agent only on the tenant the user may not see,
    // and a control process with its agent on the tenant the user may see
    final String visibleTenant = "tenant-visible-" + UUID.randomUUID();
    final String hiddenTenant = "tenant-hidden-" + UUID.randomUUID();
    final String processKey = uniqueKey();
    persistProcessDefinition(processKey, visibleTenant);
    persistProcessDefinition(processKey, hiddenTenant);
    persistAgentDefinition(processKey, hiddenTenant);
    final String controlKey = uniqueKey();
    persistProcessDefinition(controlKey, visibleTenant);
    persistAgentDefinition(controlKey, visibleTenant);

    // when
    final List<DefinitionResponseDto> processes =
        withUserAuthorizedFor(List.of(visibleTenant), this::processesWithAgents);

    // then
    assertThat(processes).extracting(DefinitionResponseDto::getKey).containsExactly(controlKey);
  }

  @Test
  void shouldKeepNoProcessWhenPhase2IsOff() {
    // given
    final String agenticKey = uniqueKey();
    persistProcessDefinition(agenticKey, ZEEBE_DEFAULT_TENANT_ID);
    persistAgentDefinition(agenticKey, ZEEBE_DEFAULT_TENANT_ID);
    setAgenticPhase2Enabled(false);

    // when
    final List<DefinitionResponseDto> processes = processesWithAgents(USER_ID);

    // then
    assertThat(processes).isEmpty();
  }

  /**
   * The definitions the keys endpoint keeps with {@code onlyWithAgents=true} and no collection
   * scope. The HTTP binding of the parameter is covered by {@code DefinitionRestServiceKeysTest}.
   */
  private List<DefinitionResponseDto> processesWithAgents(final String userId) {
    final DefinitionService definitionService =
        embeddedOptimizeExtension.getBean(DefinitionService.class);
    return definitionService.filterProcessDefinitionsWithAgents(
        definitionService.getFullyImportedDefinitions(DefinitionType.PROCESS, userId));
  }

  private void persistProcessDefinition(final String key, final String tenantId) {
    persistProcessDefinitions(
        List.of(
            ProcessDefinitionOptimizeDto.builder()
                .id(key + ":1:" + tenantId)
                .key(key)
                .version("1")
                .name(key)
                .dataSource(new ZeebeDataSourceDto("test-source", 1))
                .tenantId(tenantId)
                .bpmn20Xml("<definitions/>")
                .build()));
  }

  private void persistAgentDefinition(final String processKey, final String tenantId) {
    final AgentDefinitionDto agentDefinition = new AgentDefinitionDto();
    agentDefinition.setAgentId(processKey + ":agent");
    agentDefinition.setTenantId(tenantId);
    agentDefinition.setProcessDefinitionKey(processKey);
    agentDefinition.setFlowNodeId("agent");
    agentDefinition.setName("Agent");
    agentDefinition.setAgentType("AI_AGENT_TASK");
    agentDefinition.setProcessDefinitionVersions(List.of("1"));
    embeddedOptimizeExtension
        .getBean(DatabaseClient.class)
        .executeImportRequestsAsBulk(
            "test agent definitions",
            embeddedOptimizeExtension
                .getBean(AgentDefinitionWriter.class)
                .generateAgentDefinitionImports(List.of(agentDefinition)),
            false);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  /**
   * Tenant authorizations come from Identity through {@link CCSMTokenService}; it is swapped on the
   * shared authorization service for the call instead of replaced as a bean, which would start a
   * second Spring context.
   */
  private <T> T withUserAuthorizedFor(
      final List<String> tenantIds, final Function<String, T> callAsUser) {
    final CamundaCCSMTenantAuthorizationService tenantAuthorizationService =
        embeddedOptimizeExtension.getBean(CamundaCCSMTenantAuthorizationService.class);
    final Object originalTokenService =
        ReflectionTestUtils.getField(tenantAuthorizationService, "ccsmTokenService");
    // a new user per call, because authorized tenants are cached per user
    final String userId = "user-" + UUID.randomUUID();
    final String token = "token-" + userId;
    final CCSMTokenService tokenService = mock(CCSMTokenService.class);
    when(tokenService.getCurrentUserIdFromAuthToken()).thenReturn(Optional.of(userId));
    when(tokenService.getCurrentUserAuthToken()).thenReturn(Optional.of(token));
    when(tokenService.getAuthorizedTenantsFromToken(token))
        .thenReturn(
            tenantIds.stream()
                .map(tenantId -> new TenantDto(tenantId, tenantId, ZEEBE_DATA_SOURCE))
                .toList());
    embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(true);
    ReflectionTestUtils.setField(tenantAuthorizationService, "ccsmTokenService", tokenService);
    try {
      return callAsUser.apply(userId);
    } finally {
      ReflectionTestUtils.setField(
          tenantAuthorizationService, "ccsmTokenService", originalTokenService);
      embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(false);
    }
  }

  private void setAgenticPhase2Enabled(final boolean enabled) {
    embeddedOptimizeExtension
        .getConfigurationService()
        .getAgenticPhase2Configuration()
        .setEnabled(enabled);
    embeddedOptimizeExtension.reloadConfiguration();
  }

  private static String uniqueKey() {
    return "process-with-agents-" + UUID.randomUUID();
  }
}
