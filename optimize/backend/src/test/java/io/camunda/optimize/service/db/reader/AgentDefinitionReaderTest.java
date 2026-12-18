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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AgentDefinitionReaderTest {

  @Test
  void shouldKeepOnlyKeysWhoseAgentIsOnAGivenTenant() {
    // given
    final List<AgentDefinitionDto> agentDefinitions =
        List.of(
            agentDefinition("visible", "tenant-a"),
            agentDefinition("hidden", "tenant-b"),
            agentDefinition("unrequested", "tenant-a"));

    // when
    final Set<String> keys =
        AgentDefinitionReader.keysOnGivenTenants(
            agentDefinitions, Map.of("visible", Set.of("tenant-a"), "hidden", Set.of("tenant-a")));

    // then
    assertThat(keys).containsExactly("visible");
  }

  @Test
  void shouldMatchAgentsWithoutATenantToTheNullTenant() {
    // given
    final Set<String> noTenant = new HashSet<>();
    noTenant.add(null);

    // when
    final Set<String> keys =
        AgentDefinitionReader.keysOnGivenTenants(
            List.of(agentDefinition("untenanted", null), agentDefinition("tenanted", null)),
            Map.of("untenanted", noTenant, "tenanted", Set.of("tenant-a")));

    // then
    assertThat(keys).containsExactly("untenanted");
  }

  private static AgentDefinitionDto agentDefinition(final String key, final String tenantId) {
    final AgentDefinitionDto definition = new AgentDefinitionDto();
    definition.setProcessDefinitionKey(key);
    definition.setTenantId(tenantId);
    return definition;
  }
}
