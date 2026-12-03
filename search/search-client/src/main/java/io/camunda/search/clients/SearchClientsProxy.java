/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients;

import io.camunda.search.clients.impl.NoopSearchClientsProxy;
import io.camunda.search.clients.tenant.PhysicalTenantScoped;
import io.camunda.security.core.auth.SecurityContext;

public interface SearchClientsProxy
    extends AgentDefinitionSearchClient,
        AgentHistorySearchClient,
        AgentInstanceSearchClient,
        AuditLogSearchClient,
        AuthorizationSearchClient,
        BatchOperationSearchClient,
        CommentSearchClient,
        DecisionDefinitionSearchClient,
        DecisionInstanceSearchClient,
        DecisionRequirementSearchClient,
        FlowNodeInstanceSearchClient,
        FormSearchClient,
        GroupSearchClient,
        IncidentSearchClient,
        JobSearchClient,
        MappingRuleSearchClient,
        MessageSubscriptionSearchClient,
        ProcessDefinitionSearchClient,
        ProcessInstanceSearchClient,
        RoleSearchClient,
        SequenceFlowSearchClient,
        TenantSearchClient,
        UsageMetricsSearchClient,
        UserTaskSearchClient,
        UserSearchClient,
        VariableSearchClient,
        ClusterVariableSearchClient,
        VariableHistorySearchClient,
        GlobalListenerSearchClient,
        DeployedResourceSearchClient,
        WaitStateSearchClient,
        PhysicalTenantScoped<SearchClientsProxy> {

  @Override
  SearchClientsProxy withPhysicalTenant(final String physicalTenantId);

  @Override
  SearchClientsProxy withSecurityContext(SecurityContext securityContext);

  /**
   * Creates a no-op search client proxy. For usage in test environments where search is not
   * available.
   */
  static SearchClientsProxy noop() {
    return new NoopSearchClientsProxy();
  }
}
