/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.reader;

import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public interface AgentDefinitionReader {

  /**
   * Returns the agent definitions of the given processes, each read only on the tenants given for
   * its process definition key. A {@code null} tenant id stands for definitions without a tenant.
   */
  List<AgentDefinitionDto> getAgentDefinitions(
      Map<String, Set<String>> tenantIdsByProcessDefinitionKey);

  /**
   * The tenants of all the given processes. The readers search the definitions of the given
   * processes on these tenants, with a fixed number of clauses however many processes there are,
   * and keep those on a tenant given for their process with {@link #isRequested}.
   */
  static List<String> allTenantIds(final Map<String, Set<String>> tenantIdsByProcessDefinitionKey) {
    final Set<String> tenantIds = new HashSet<>();
    tenantIdsByProcessDefinitionKey.values().forEach(tenantIds::addAll);
    return new ArrayList<>(tenantIds);
  }

  static boolean isRequested(
      final AgentDefinitionDto agentDefinition,
      final Map<String, Set<String>> tenantIdsByProcessDefinitionKey) {
    final Set<String> tenantIds =
        tenantIdsByProcessDefinitionKey.get(agentDefinition.getProcessDefinitionKey());
    return tenantIds != null
        && tenantIds.stream()
            .anyMatch(tenantId -> Objects.equals(tenantId, agentDefinition.getTenantId()));
  }
}
