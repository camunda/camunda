/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.impl;

import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.search.entities.AgentDefinitionEntity;
import io.camunda.search.entities.AgentInstanceEntity;
import io.camunda.search.entities.AgentInstanceHistoryEntity;
import io.camunda.search.entities.AuditLogEntity;
import io.camunda.search.entities.AuthorizationEntity;
import io.camunda.search.entities.BatchOperationEntity;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationItemEntity;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.ClusterVariableEntity;
import io.camunda.search.entities.CorrelatedMessageSubscriptionEntity;
import io.camunda.search.entities.DecisionDefinitionEntity;
import io.camunda.search.entities.DecisionInstanceEntity;
import io.camunda.search.entities.DecisionRequirementsEntity;
import io.camunda.search.entities.DeployedResourceEntity;
import io.camunda.search.entities.FlowNodeInstanceEntity;
import io.camunda.search.entities.FormEntity;
import io.camunda.search.entities.GlobalJobStatisticsEntity;
import io.camunda.search.entities.GlobalListenerEntity;
import io.camunda.search.entities.GlobalListenerType;
import io.camunda.search.entities.GroupEntity;
import io.camunda.search.entities.GroupMemberEntity;
import io.camunda.search.entities.IncidentEntity;
import io.camunda.search.entities.IncidentProcessInstanceStatisticsByDefinitionEntity;
import io.camunda.search.entities.IncidentProcessInstanceStatisticsByErrorEntity;
import io.camunda.search.entities.JobEntity;
import io.camunda.search.entities.JobErrorStatisticsEntity;
import io.camunda.search.entities.JobTimeSeriesStatisticsEntity;
import io.camunda.search.entities.JobTypeStatisticsEntity;
import io.camunda.search.entities.JobWorkerStatisticsEntity;
import io.camunda.search.entities.MappingRuleEntity;
import io.camunda.search.entities.MessageSubscriptionEntity;
import io.camunda.search.entities.ProcessDefinitionEntity;
import io.camunda.search.entities.ProcessDefinitionInstanceStatisticsEntity;
import io.camunda.search.entities.ProcessDefinitionInstanceVersionStatisticsEntity;
import io.camunda.search.entities.ProcessDefinitionMessageSubscriptionStatisticsEntity;
import io.camunda.search.entities.ProcessFlowNodeStatisticsEntity;
import io.camunda.search.entities.ProcessInstanceEntity;
import io.camunda.search.entities.RoleEntity;
import io.camunda.search.entities.RoleMemberEntity;
import io.camunda.search.entities.SequenceFlowEntity;
import io.camunda.search.entities.TenantEntity;
import io.camunda.search.entities.TenantMemberEntity;
import io.camunda.search.entities.UsageMetricStatisticsEntity;
import io.camunda.search.entities.UsageMetricTUStatisticsEntity;
import io.camunda.search.entities.UserEntity;
import io.camunda.search.entities.UserTaskEntity;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.entities.VariableHistoryItemEntity;
import io.camunda.search.entities.WaitStateEntity;
import io.camunda.search.entities.WaitStateStatisticsEntity;
import io.camunda.search.exception.NoSecondaryStorageException;
import io.camunda.search.filter.ProcessDefinitionStatisticsFilter;
import io.camunda.search.query.AgentDefinitionQuery;
import io.camunda.search.query.AgentInstanceHistoryQuery;
import io.camunda.search.query.AgentInstanceQuery;
import io.camunda.search.query.AuditLogQuery;
import io.camunda.search.query.AuthorizationQuery;
import io.camunda.search.query.BatchOperationItemQuery;
import io.camunda.search.query.BatchOperationQuery;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.ClusterVariableQuery;
import io.camunda.search.query.CorrelatedMessageSubscriptionQuery;
import io.camunda.search.query.DecisionDefinitionQuery;
import io.camunda.search.query.DecisionInstanceQuery;
import io.camunda.search.query.DecisionRequirementsQuery;
import io.camunda.search.query.DeployedResourceQuery;
import io.camunda.search.query.ElementInstanceWaitStateQuery;
import io.camunda.search.query.FlowNodeInstanceQuery;
import io.camunda.search.query.FormQuery;
import io.camunda.search.query.GlobalJobStatisticsQuery;
import io.camunda.search.query.GlobalListenerQuery;
import io.camunda.search.query.GroupMemberQuery;
import io.camunda.search.query.GroupQuery;
import io.camunda.search.query.IncidentProcessInstanceStatisticsByDefinitionQuery;
import io.camunda.search.query.IncidentProcessInstanceStatisticsByErrorQuery;
import io.camunda.search.query.IncidentQuery;
import io.camunda.search.query.JobErrorStatisticsQuery;
import io.camunda.search.query.JobQuery;
import io.camunda.search.query.JobTimeSeriesStatisticsQuery;
import io.camunda.search.query.JobTypeStatisticsQuery;
import io.camunda.search.query.JobWorkerStatisticsQuery;
import io.camunda.search.query.MappingRuleQuery;
import io.camunda.search.query.MessageSubscriptionQuery;
import io.camunda.search.query.ProcessDefinitionInstanceStatisticsQuery;
import io.camunda.search.query.ProcessDefinitionInstanceVersionStatisticsQuery;
import io.camunda.search.query.ProcessDefinitionMessageSubscriptionStatisticsQuery;
import io.camunda.search.query.ProcessDefinitionQuery;
import io.camunda.search.query.ProcessInstanceQuery;
import io.camunda.search.query.RoleMemberQuery;
import io.camunda.search.query.RoleQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.SequenceFlowQuery;
import io.camunda.search.query.TenantMemberQuery;
import io.camunda.search.query.TenantQuery;
import io.camunda.search.query.UsageMetricsQuery;
import io.camunda.search.query.UsageMetricsTUQuery;
import io.camunda.search.query.UserQuery;
import io.camunda.search.query.UserTaskQuery;
import io.camunda.search.query.VariableHistoryItemQuery;
import io.camunda.search.query.VariableNameQuery;
import io.camunda.search.query.VariableQuery;
import io.camunda.security.core.auth.SecurityContext;
import java.util.List;

public class NoDBSearchClientsProxy implements SearchClientsProxy {

  @Override
  public AgentDefinitionEntity getAgentDefinition(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<AgentDefinitionEntity> searchAgentDefinitions(
      final AgentDefinitionQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public AgentInstanceEntity getAgentInstance(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<AgentInstanceEntity> searchAgentInstances(
      final AgentInstanceQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public CaseEntity getCase(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<CaseEntity> searchCases(final CaseQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<AgentInstanceHistoryEntity> searchAgentHistoryItems(
      final AgentInstanceHistoryQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public AuthorizationEntity getAuthorization(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<AuthorizationEntity> searchAuthorizations(
      final AuthorizationQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public BatchOperationEntity getBatchOperation(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<BatchOperationEntity> searchBatchOperations(
      final BatchOperationQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<BatchOperationItemEntity> searchBatchOperationItems(
      final BatchOperationItemQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public DecisionDefinitionEntity getDecisionDefinition(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<DecisionDefinitionEntity> searchDecisionDefinitions(
      final DecisionDefinitionQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public DecisionInstanceEntity getDecisionInstance(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<DecisionInstanceEntity> searchDecisionInstances(
      final DecisionInstanceQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public DecisionRequirementsEntity getDecisionRequirements(
      final long key, final boolean includeXml) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<DecisionRequirementsEntity> searchDecisionRequirements(
      final DecisionRequirementsQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public FlowNodeInstanceEntity getFlowNodeInstance(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<FlowNodeInstanceEntity> searchFlowNodeInstances(
      final FlowNodeInstanceQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public FormEntity getForm(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<FormEntity> searchForms(final FormQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public GroupEntity getGroup(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<GroupEntity> searchGroups(final GroupQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<GroupMemberEntity> searchGroupMembers(final GroupMemberQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public IncidentEntity getIncident(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<IncidentEntity> searchIncidents(final IncidentQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<IncidentProcessInstanceStatisticsByErrorEntity>
      incidentProcessInstanceStatisticsByError(
          final IncidentProcessInstanceStatisticsByErrorQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<IncidentProcessInstanceStatisticsByDefinitionEntity>
      searchIncidentProcessInstanceStatisticsByDefinition(
          final IncidentProcessInstanceStatisticsByDefinitionQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public MappingRuleEntity getMappingRule(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<MappingRuleEntity> searchMappingRules(
      final MappingRuleQuery mappingRuleQuery) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public ProcessDefinitionEntity getProcessDefinition(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<ProcessDefinitionEntity> searchProcessDefinitions(
      final ProcessDefinitionQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public List<ProcessFlowNodeStatisticsEntity> processDefinitionFlowNodeStatistics(
      final ProcessDefinitionStatisticsFilter filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<ProcessDefinitionInstanceStatisticsEntity>
      processDefinitionInstanceStatistics(final ProcessDefinitionInstanceStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<ProcessDefinitionMessageSubscriptionStatisticsEntity>
      getProcessDefinitionMessageSubscriptionStatistics(
          final ProcessDefinitionMessageSubscriptionStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<ProcessDefinitionInstanceVersionStatisticsEntity>
      processDefinitionInstanceVersionStatistics(
          final ProcessDefinitionInstanceVersionStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public ProcessInstanceEntity getProcessInstance(final long processInstanceKey) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<ProcessInstanceEntity> searchProcessInstances(
      final ProcessInstanceQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public List<ProcessFlowNodeStatisticsEntity> processInstanceFlowNodeStatistics(
      final long processInstanceKey) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public RoleEntity getRole(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<RoleEntity> searchRoles(final RoleQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<RoleMemberEntity> searchRoleMembers(final RoleMemberQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public TenantEntity getTenant(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<TenantEntity> searchTenants(final TenantQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<TenantMemberEntity> searchTenantMembers(final TenantMemberQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public UserEntity getUser(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<UserEntity> searchUsers(final UserQuery userQuery) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public UserTaskEntity getUserTask(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<UserTaskEntity> searchUserTasks(final UserTaskQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public VariableEntity getVariable(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<VariableEntity> searchVariables(final VariableQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<VariableHistoryItemEntity> searchVariableHistoryItems(
      final VariableHistoryItemQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public VariableHistoryItemEntity getVariableHistoryItem(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public List<String> searchVariableNames(final VariableNameQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<SequenceFlowEntity> searchSequenceFlows(final SequenceFlowQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<MessageSubscriptionEntity> searchMessageSubscriptions(
      final MessageSubscriptionQuery filter) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<CorrelatedMessageSubscriptionEntity>
      searchCorrelatedMessageSubscriptions(final CorrelatedMessageSubscriptionQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public MessageSubscriptionEntity getMessageSubscription(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public AuditLogEntity getAuditLog(final String id) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<AuditLogEntity> searchAuditLogs(final AuditLogQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public ClusterVariableEntity getClusterVariable(final String tenant, final String name) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public ClusterVariableEntity getClusterVariable(final String name) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<ClusterVariableEntity> searchClusterVariables(
      final ClusterVariableQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchClientsProxy withPhysicalTenant(final String physicalTenantId) {
    return this;
  }

  @Override
  public SearchClientsProxy withSecurityContext(final SecurityContext securityContext) {
    return this;
  }

  @Override
  public UsageMetricStatisticsEntity usageMetricStatistics(final UsageMetricsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public UsageMetricTUStatisticsEntity usageMetricTUStatistics(final UsageMetricsTUQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<JobEntity> searchJobs(final JobQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public GlobalJobStatisticsEntity getGlobalJobStatistics(final GlobalJobStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<JobTypeStatisticsEntity> getJobTypeStatistics(
      final JobTypeStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<JobWorkerStatisticsEntity> getJobWorkerStatistics(
      final JobWorkerStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<JobTimeSeriesStatisticsEntity> getJobTimeSeriesStatistics(
      final JobTimeSeriesStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<JobErrorStatisticsEntity> getJobErrorStatistics(
      final JobErrorStatisticsQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public GlobalListenerEntity getGlobalListener(
      final String listenerId, final GlobalListenerType listenerType) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<GlobalListenerEntity> searchGlobalListeners(
      final GlobalListenerQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public DeployedResourceEntity getDeployedResource(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public DeployedResourceEntity getDeployedResourceMetadata(final long key) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<DeployedResourceEntity> searchDeployedResources(
      final DeployedResourceQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public SearchQueryResult<WaitStateEntity> searchWaitStates(
      final ElementInstanceWaitStateQuery query) {
    throw new NoSecondaryStorageException();
  }

  @Override
  public List<WaitStateStatisticsEntity> waitStateStatistics(final long processInstanceKey) {
    throw new NoSecondaryStorageException();
  }
}
