/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.reader;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AgentDefinitionReaderTest {

  // The readers search every requested process on every requested tenant, so they also find
  // definitions on a tenant that was only requested for another process.
  @Test
  void shouldOnlyKeepDefinitionsOnATenantRequestedForTheirProcess() {
    // given
    final Map<String, Set<String>> tenantIdsByProcessDefinitionKey =
        Map.of("process-a", tenants("tenant-1"), "process-b", tenants("tenant-2", null));

    // when / then
    assertThat(isRequested("process-a", "tenant-1", tenantIdsByProcessDefinitionKey)).isTrue();
    assertThat(isRequested("process-a", "tenant-2", tenantIdsByProcessDefinitionKey)).isFalse();
    assertThat(isRequested("process-b", null, tenantIdsByProcessDefinitionKey)).isTrue();
    assertThat(isRequested("process-a", null, tenantIdsByProcessDefinitionKey)).isFalse();
    assertThat(isRequested("process-c", "tenant-1", tenantIdsByProcessDefinitionKey)).isFalse();
  }

  @Test
  void shouldSearchTheTenantsOfAllRequestedProcesses() {
    // when
    final var tenantIds =
        AgentDefinitionReader.allTenantIds(
            Map.of("process-a", tenants("tenant-1"), "process-b", tenants("tenant-1", null)));

    // then
    assertThat(tenantIds).containsExactlyInAnyOrder("tenant-1", null);
  }

  private static boolean isRequested(
      final String processDefinitionKey,
      final String tenantId,
      final Map<String, Set<String>> tenantIdsByProcessDefinitionKey) {
    final AgentDefinitionDto agentDefinition = new AgentDefinitionDto();
    agentDefinition.setProcessDefinitionKey(processDefinitionKey);
    agentDefinition.setTenantId(tenantId);
    return AgentDefinitionReader.isRequested(agentDefinition, tenantIdsByProcessDefinitionKey);
  }

  private static Set<String> tenants(final String... tenantIds) {
    return new HashSet<>(Arrays.asList(tenantIds));
  }
}
