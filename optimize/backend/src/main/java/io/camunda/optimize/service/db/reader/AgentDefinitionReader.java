/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.reader;

import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

public interface AgentDefinitionReader {

  /**
   * Returns the agent definitions of the given processes, each read only on the tenants given for
   * its process definition key. A {@code null} tenant id stands for definitions without a tenant.
   */
  List<AgentDefinitionDto> getAgentDefinitions(
      Map<String, Set<String>> tenantIdsByProcessDefinitionKey);

  /**
   * Returns the given process definition keys that have an agent definition on at least one of the
   * tenants given for them. A {@code null} tenant id stands for definitions without a tenant.
   *
   * <p>Unlike {@link #getAgentDefinitions}, the request does not grow by a clause per key, so it
   * stays within the database's clause limit for users who can see many processes.
   */
  Set<String> getProcessDefinitionKeysWithAgents(
      Map<String, Set<String>> tenantIdsByProcessDefinitionKey);

  /**
   * Keeps the keys of the given agent definitions whose tenant is one given for their process
   * definition key. The definitions only need their key and tenant id.
   */
  static Set<String> keysOnGivenTenants(
      final List<AgentDefinitionDto> agentDefinitions,
      final Map<String, Set<String>> tenantIdsByProcessDefinitionKey) {
    return agentDefinitions.stream()
        .filter(
            definition ->
                tenantIdsByProcessDefinitionKey
                    .getOrDefault(definition.getProcessDefinitionKey(), Set.of())
                    .stream()
                    // Set.contains(null) throws on immutable sets, and null is a valid tenant id
                    .anyMatch(tenantId -> Objects.equals(tenantId, definition.getTenantId())))
        .map(AgentDefinitionDto::getProcessDefinitionKey)
        .collect(Collectors.toSet());
  }
}
