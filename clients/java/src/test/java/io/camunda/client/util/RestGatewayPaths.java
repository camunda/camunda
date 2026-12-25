/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.client.util;

import static io.camunda.client.impl.http.HttpClientFactory.CLUSTER_API_PATH;
import static io.camunda.client.impl.http.HttpClientFactory.REST_API_PATH;

public class RestGatewayPaths {

  private static final String URL_AUTHORIZATION = REST_API_PATH + "/authorizations/%s";
  private static final String URL_AUTHORIZATIONS = REST_API_PATH + "/authorizations";
  private static final String URL_AGENT_DEFINITION = REST_API_PATH + "/agent-definitions/%s";
  private static final String URL_AGENT_DEFINITIONS_SEARCH =
      REST_API_PATH + "/agent-definitions/search";
  private static final String URL_AGENT_INSTANCES = REST_API_PATH + "/agent-instances";
  private static final String URL_AGENT_INSTANCE = REST_API_PATH + "/agent-instances/%s";
  private static final String URL_AGENT_HISTORY_SEARCH =
      REST_API_PATH + "/agent-instances/%s/history/search";
  private static final String URL_AGENT_INSTANCES_SEARCH =
      REST_API_PATH + "/agent-instances/search";
  private static final String URL_CASE = REST_API_PATH + "/cases/%s";
  private static final String URL_CASES_SEARCH = REST_API_PATH + "/cases/search";
  private static final String URL_BATCH_OPERATION = REST_API_PATH + "/batch-operations/%s";
  private static final String URL_BATCH_OPERATIONS_SEARCH =
      REST_API_PATH + "/batch-operations/search";
  private static final String URL_CLUSTER_VARIABLES = REST_API_PATH + "/cluster-variables";
  private static final String URL_CLUSTER_VARIABLES_CREATE_GLOBAL =
      URL_CLUSTER_VARIABLES + "/global";
  private static final String URL_CLUSTER_VARIABLES_CREATE_TENANT =
      URL_CLUSTER_VARIABLES + "/tenants/%s";
  private static final String URL_CLUSTER_VARIABLES_GET_GLOBAL =
      URL_CLUSTER_VARIABLES + "/global/%s";
  private static final String URL_CLUSTER_VARIABLES_GET_TENANT =
      URL_CLUSTER_VARIABLES + "/tenants/%s/%s";
  private static final String URL_CLUSTER_VARIABLES_UPDATE_GLOBAL =
      URL_CLUSTER_VARIABLES + "/global/%s";
  private static final String URL_CLUSTER_VARIABLES_UPDATE_TENANT =
      URL_CLUSTER_VARIABLES + "/tenants/%s/%s";
  private static final String URL_CLUSTER_VARIABLES_SEARCH = URL_CLUSTER_VARIABLES + "/search";
  private static final String URL_CLOCK = REST_API_PATH + "/clock";
  private static final String URL_CLOCK_ADD = REST_API_PATH + "/clock/add";
  private static final String URL_CLOCK_RESET = REST_API_PATH + "/clock/reset";
  private static final String URL_CONDITIONAL_EVALUATION =
      REST_API_PATH + "/conditionals/evaluation";
  private static final String URL_DECISION_DEFINITION = REST_API_PATH + "/decision-definitions/%s";
  private static final String URL_DECISION_EVALUATION =
      REST_API_PATH + "/decision-definitions/evaluation";
  private static final String URL_DECISION_INSTANCE = REST_API_PATH + "/decision-instances/%s";
  private static final String URL_DECISION_REQUIREMENTS =
      REST_API_PATH + "/decision-requirements/%s";
  private static final String URL_DECISION_INSTANCE_DELETION =
      REST_API_PATH + "/decision-instances/%s/deletion";
  private static final String URL_DECISION_INSTANCES_DELETION =
      REST_API_PATH + "/decision-instances/deletion";
  private static final String URL_DEPLOYMENTS = REST_API_PATH + "/deployments";
  private static final String URL_ELEMENT_INSTANCE = REST_API_PATH + "/element-instances/%s";
  private static final String URL_EXPRESSION_EVALUATION = REST_API_PATH + "/expression/evaluation";
  private static final String URL_GROUP = REST_API_PATH + "/groups/%s";
  private static final String URL_GROUPS = REST_API_PATH + "/groups";
  private static final String URL_INCIDENT = REST_API_PATH + "/incidents/%s";
  private static final String URL_INCIDENT_RESOLUTION = REST_API_PATH + "/incidents/%s/resolution";
  private static final String URL_JOB_ACTIVATION = REST_API_PATH + "/jobs/activation";
  private static final String URL_MAPPING_RULES = REST_API_PATH + "/mapping-rules";
  private static final String URL_MAPPING_RULE = URL_MAPPING_RULES + "/%s";
  private static final String URL_MESSAGE_PUBLICATION = REST_API_PATH + "/messages/publication";
  private static final String URL_MESSAGE_CORRELATION = REST_API_PATH + "/messages/correlation";
  private static final String URL_PROCESS_DEFINITION = REST_API_PATH + "/process-definitions/%s";
  private static final String URL_PROCESS_DEFINITIONS_SUSPENSION =
      REST_API_PATH + "/process-definitions/suspension";
  private static final String URL_PROCESS_DEFINITIONS_RESUMPTION =
      REST_API_PATH + "/process-definitions/resumption";
  private static final String URL_PROCESS_DEFINITION_FORM =
      REST_API_PATH + "/process-definitions/%s/form";
  private static final String URL_PROCESS_INSTANCE = REST_API_PATH + "/process-instances/%s";
  private static final String URL_PROCESS_INSTANCE_CANCELLATION =
      REST_API_PATH + "/process-instances/%s/cancellation";
  private static final String URL_PROCESS_INSTANCE_DELETION =
      REST_API_PATH + "/process-instances/%s/deletion";
  private static final String URL_PROCESS_INSTANCE_SUSPENSION =
      REST_API_PATH + "/process-instances/%s/suspension";
  private static final String URL_PROCESS_INSTANCE_RESUMPTION =
      REST_API_PATH + "/process-instances/%s/resumption";
  private static final String URL_PROCESS_INSTANCE_CALL_HIERARCHY =
      REST_API_PATH + "/process-instances/%s/call-hierarchy";
  private static final String URL_PROCESS_INSTANCE_SEQUENCE_FLOWS =
      REST_API_PATH + "/process-instances/%s/sequence-flows";
  private static final String URL_PROCESS_INSTANCE_WAIT_STATE_STATISTICS =
      REST_API_PATH + "/process-instances/%s/statistics/wait-states";
  private static final String URL_PROCESS_INSTANCES = REST_API_PATH + "/process-instances";
  private static final String URL_PROCESS_INSTANCES_CANCELLATION =
      REST_API_PATH + "/process-instances/cancellation";
  private static final String URL_PROCESS_INSTANCES_SUSPENSION =
      REST_API_PATH + "/process-instances/suspension";
  private static final String URL_PROCESS_INSTANCES_RESUMPTION =
      REST_API_PATH + "/process-instances/resumption";
  private static final String URL_PROCESS_INSTANCES_DELETION =
      REST_API_PATH + "/process-instances/deletion";
  private static final String URL_PROCESS_INSTANCES_INCIDENT_RESOLUTION =
      REST_API_PATH + "/process-instances/incident-resolution";
  private static final String URL_PROCESS_INSTANCES_MIGRATION =
      REST_API_PATH + "/process-instances/migration";
  private static final String URL_PROCESS_INSTANCES_MODIFICATION =
      REST_API_PATH + "/process-instances/modification";
  private static final String URL_JOBS_BATCH_UPDATE = REST_API_PATH + "/jobs/batch-update";
  private static final String URL_RESOURCE_DELETION = REST_API_PATH + "/resources/%s/deletion";
  private static final String URL_ROLE = REST_API_PATH + "/roles/%s";
  private static final String URL_ROLES = REST_API_PATH + "/roles";
  private static final String URL_SECRETS = REST_API_PATH + "/secrets";
  private static final String URL_SECRETS_RESOLVE = URL_SECRETS + "/resolve";
  private static final String URL_SECRETS_LIST = URL_SECRETS + "/list";
  private static final String URL_SIGNAL_BROADCAST = REST_API_PATH + "/signals/broadcast";
  private static final String URL_TENANT = REST_API_PATH + "/tenants/%s";
  private static final String URL_TENANTS = REST_API_PATH + "/tenants";
  private static final String URL_TOPOLOGY = REST_API_PATH + "/topology";
  private static final String URL_STATUS = CLUSTER_API_PATH + "/status";
  private static final String URL_USAGE_METRICS = REST_API_PATH + "/system/usage-metrics";
  private static final String URL_USER = REST_API_PATH + "/users/%s";
  private static final String URL_USERS = REST_API_PATH + "/users";
  private static final String URL_USER_TASK = REST_API_PATH + "/user-tasks/%s";
  private static final String URL_USER_TASK_SEARCH = REST_API_PATH + "/user-tasks/search";
  private static final String URL_USER_TASK_ASSIGNMENT =
      REST_API_PATH + "/user-tasks/%s/assignment";
  private static final String URL_USER_TASK_COMPLETION =
      REST_API_PATH + "/user-tasks/%s/completion";
  private static final String URL_USER_TASK_FORM = REST_API_PATH + "/user-tasks/%s/form";
  private static final String URL_USER_TASK_LOOKUP = REST_API_PATH + "/user-tasks/%s/lookup";
  private static final String URL_USER_TASK_UNASSIGNMENT =
      REST_API_PATH + "/user-tasks/%s/assignee";
  private static final String URL_USER_TASK_UPDATE = REST_API_PATH + "/user-tasks/%s";
  private static final String URL_USER_TASK_AUDIT_LOG =
      REST_API_PATH + "/user-tasks/%d/audit-logs/search";
  private static final String URL_VARIABLE = REST_API_PATH + "/variables/%s";
  private static final String URL_AUDIT_LOG_GET = REST_API_PATH + "/audit-logs/%s";
  private static final String URL_AUDIT_LOG_SEARCH = REST_API_PATH + "/audit-logs/search";
  private static final String URL_ELEMENT_INSTANCE_WAIT_STATE_SEARCH =
      REST_API_PATH + "/element-instances/wait-states/search";
  private static final String URL_CORRELATED_MESSAGE_SUBSCRIPTIONS_SEARCH =
      REST_API_PATH + "/correlated-message-subscriptions/search";
  private static final String URL_PROCESS_DEFINITION_INSTANCE_STATISTICS =
      REST_API_PATH + "/process-definitions/statistics/process-instances";
  private static final String URL_PROCESS_DEFINITION_INSTANCE_VERSION_STATISTICS =
      REST_API_PATH + "/process-definitions/statistics/process-instances-by-version";
  private static final String URL_INCIDENT_PROCESS_INSTANCE_STATISTICS_BY_PROCESS_DEFINITION =
      REST_API_PATH + "/incidents/statistics/process-instances-by-definition";
  private static final String URL_RESOURCE = REST_API_PATH + "/resources/%s";
  private static final String URL_RESOURCE_CONTENT = URL_RESOURCE + "/content";
  private static final String URL_RESOURCE_CONTENT_BINARY = URL_RESOURCE + "/content/binary";
  private static final String URL_INCIDENT_PROCESS_INSTANCE_STATISTICS_BY_ERROR =
      REST_API_PATH + "/incidents/statistics/process-instances-by-error";
  private static final String URL_GLOBAL_JOB_STATISTICS = REST_API_PATH + "/jobs/statistics/global";
  private static final String URL_JOB_TYPE_STATISTICS = REST_API_PATH + "/jobs/statistics/by-types";
  private static final String URL_JOB_WORKER_STATISTICS =
      REST_API_PATH + "/jobs/statistics/by-workers";
  private static final String URL_JOB_TIME_SERIES_STATISTICS =
      REST_API_PATH + "/jobs/statistics/time-series";
  private static final String URL_JOB_ERROR_STATISTICS = REST_API_PATH + "/jobs/statistics/errors";

  /**
   * @return the topology request URL
   */
  public static String getTopologyUrl() {
    return URL_TOPOLOGY;
  }

  /**
   * @return the status request URL
   */
  public static String getStatusUrl() {
    return URL_STATUS;
  }

  /**
   * @return the job activation request URL
   */
  public static String getJobActivationUrl() {
    return URL_JOB_ACTIVATION;
  }

  /**
   * @param userTaskKey the user task key to get the URL for
   * @return the user task assignment request URL
   */
  public static String getUserTaskAssignmentUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_ASSIGNMENT, userTaskKey);
  }

  /**
   * @param userTaskKey the user task key to get the URL for
   * @return the user task completion request URL
   */
  public static String getUserTaskCompletionUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_COMPLETION, userTaskKey);
  }

  /**
   * @param userTaskKey the user task key to get the URL for
   * @return the user task unassignment request URL
   */
  public static String getUserTaskUnassignmentUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_UNASSIGNMENT, userTaskKey);
  }

  /**
   * @param userTaskKey the user task key to get the URL for
   * @return the user task update request URL
   */
  public static String getUserTaskUpdateUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_UPDATE, userTaskKey);
  }

  /**
   * @return message publication request URL
   */
  public static String getMessagePublicationUrl() {
    return URL_MESSAGE_PUBLICATION;
  }

  /**
   * @return get clock request URL
   */
  public static String getClockUrl() {
    return URL_CLOCK;
  }

  /**
   * @return pin clock request URL
   */
  public static String getClockPinUrl() {
    return URL_CLOCK;
  }

  /**
   * @return add clock request URL
   */
  public static String getClockAddUrl() {
    return URL_CLOCK_ADD;
  }

  /**
   * @return reset clock request URL
   */
  public static String getClockResetUrl() {
    return URL_CLOCK_RESET;
  }

  /**
   * @param incidentKey the key of the corresponding incident to get the URL for
   * @return resolve incident request URL
   */
  public static String getIncidentResolutionUrl(final long incidentKey) {
    return String.format(URL_INCIDENT_RESOLUTION, incidentKey);
  }

  public static String getCancelProcessUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_CANCELLATION, processInstanceKey);
  }

  public static String getDeleteProcessInstanceUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_DELETION, processInstanceKey);
  }

  public static String getSuspendProcessInstanceUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_SUSPENSION, processInstanceKey);
  }

  public static String getResumeProcessInstanceUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_RESUMPTION, processInstanceKey);
  }

  public static String getSuspendProcessDefinitionsUrl() {
    return URL_PROCESS_DEFINITIONS_SUSPENSION;
  }

  public static String getResumeProcessDefinitionsUrl() {
    return URL_PROCESS_DEFINITIONS_RESUMPTION;
  }

  public static String getBroadcastSignalUrl() {
    return URL_SIGNAL_BROADCAST;
  }

  public static String getSecretsResolveUrl() {
    return URL_SECRETS_RESOLVE;
  }

  public static String getSecretsListUrl() {
    return URL_SECRETS_LIST;
  }

  public static String getEvaluateConditionalUrl() {
    return URL_CONDITIONAL_EVALUATION;
  }

  public static String getEvaluateDecisionUrl() {
    return URL_DECISION_EVALUATION;
  }

  public static String getExpressionEvaluationUrl() {
    return URL_EXPRESSION_EVALUATION;
  }

  /**
   * @return process instances request URL
   */
  public static String getProcessInstancesUrl() {
    return URL_PROCESS_INSTANCES;
  }

  public static String getDeploymentsUrl() {
    return URL_DEPLOYMENTS;
  }

  public static String getUsageMetricsUrl() {
    return URL_USAGE_METRICS;
  }

  public static String getDecisionDefinitionUrl(final long decisionDefinitionKey) {
    return String.format(URL_DECISION_DEFINITION, decisionDefinitionKey);
  }

  public static String getCreateTenantUrl() {
    return URL_TENANTS;
  }

  public static String getCreateUserUrl() {
    return URL_USERS;
  }

  public static String getMessageCorrelationUrl() {
    return URL_MESSAGE_CORRELATION;
  }

  public static String getProcessInstanceCallHierarchyUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_CALL_HIERARCHY, processInstanceKey);
  }

  public static String getProcessInstanceWaitStateStatisticsUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_WAIT_STATE_STATISTICS, processInstanceKey);
  }

  public static String getProcessInstancesUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE, processInstanceKey);
  }

  public static String getGroupUrl(final String groupId) {
    return String.format(URL_GROUP, groupId);
  }

  public static String getProcessDefinitionFormUrl(final long processDefinitionKey) {
    return String.format(URL_PROCESS_DEFINITION_FORM, processDefinitionKey);
  }

  public static String getProcessDefinitionUrl(final long processDefinitionKey) {
    return String.format(URL_PROCESS_DEFINITION, processDefinitionKey);
  }

  public static String getUserUrl(final String username) {
    return String.format(URL_USER, username);
  }

  public static String getMappingRulesUrl() {
    return URL_MAPPING_RULES;
  }

  public static String getMappingRuleUrl(final String mappingRuleId) {
    return String.format(URL_MAPPING_RULE, mappingRuleId);
  }

  public static String getGroupsUrl() {
    return URL_GROUPS;
  }

  public static String getProcessInstancesCancelUrl() {
    return URL_PROCESS_INSTANCES_CANCELLATION;
  }

  public static String getProcessInstancesSuspendUrl() {
    return URL_PROCESS_INSTANCES_SUSPENSION;
  }

  public static String getProcessInstancesResumeUrl() {
    return URL_PROCESS_INSTANCES_RESUMPTION;
  }

  public static String getProcessInstancesDeletionUrl() {
    return URL_PROCESS_INSTANCES_DELETION;
  }

  public static String getDecisionInstancesDeletionUrl() {
    return URL_DECISION_INSTANCES_DELETION;
  }

  public static String getProcessInstancesIncidentResolutionUrl() {
    return URL_PROCESS_INSTANCES_INCIDENT_RESOLUTION;
  }

  public static String getProcessInstancesMigrateUrl() {
    return URL_PROCESS_INSTANCES_MIGRATION;
  }

  public static String getProcessInstancesModifyUrl() {
    return URL_PROCESS_INSTANCES_MODIFICATION;
  }

  public static String getJobsBatchUpdateUrl() {
    return URL_JOBS_BATCH_UPDATE;
  }

  public static String getAuthorizationsUrl() {
    return URL_AUTHORIZATIONS;
  }

  public static String getTenantUrl(final String tenantId) {
    return String.format(URL_TENANT, tenantId);
  }

  public static String getRoleUrl(final String roleId) {
    return String.format(URL_ROLE, roleId);
  }

  public static String getDecisionRequirementsUrl(final long decisionRequirementsKey) {
    return String.format(URL_DECISION_REQUIREMENTS, decisionRequirementsKey);
  }

  public static String getIncidentUrl(final long incidentKey) {
    return String.format(URL_INCIDENT, incidentKey);
  }

  public static String getDecisionInstanceUrl(final String decisionInstanceId) {
    return String.format(URL_DECISION_INSTANCE, decisionInstanceId);
  }

  public static String getDeleteDecisionInstanceUrl(final long decisionInstanceKey) {
    return String.format(URL_DECISION_INSTANCE_DELETION, decisionInstanceKey);
  }

  public static String getUserTaskFormUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_FORM, userTaskKey);
  }

  public static String getProcessInstanceSequenceFlowsUrl(final long processInstanceKey) {
    return String.format(URL_PROCESS_INSTANCE_SEQUENCE_FLOWS, processInstanceKey);
  }

  public static String getBatchOperationUrl(final String batchOperationKey) {
    return String.format(URL_BATCH_OPERATION, batchOperationKey);
  }

  public static String getBatchOperationsSearchUrl() {
    return URL_BATCH_OPERATIONS_SEARCH;
  }

  public static String getVariableUrl(final long variableKey) {
    return String.format(URL_VARIABLE, variableKey);
  }

  public static String getRolesUrl() {
    return URL_ROLES;
  }

  public static String getAuthorizationUrl(final long authorizationKey) {
    return String.format(URL_AUTHORIZATION, authorizationKey);
  }

  public static String getUserTaskUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK, userTaskKey);
  }

  public static String getUserTaskSearchUrl() {
    return URL_USER_TASK_SEARCH;
  }

  public static String getUserTaskLookupUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_LOOKUP, userTaskKey);
  }

  public static String getElementInstanceUrl(final long elementInstanceKey) {
    return String.format(URL_ELEMENT_INSTANCE, elementInstanceKey);
  }

  public static String getClusterVariablesUrl() {
    return URL_CLUSTER_VARIABLES;
  }

  public static String getClusterVariablesCreateGlobalUrl() {
    return URL_CLUSTER_VARIABLES_CREATE_GLOBAL;
  }

  public static String getClusterVariablesCreateTenantUrl(final String tenantId) {
    return String.format(URL_CLUSTER_VARIABLES_CREATE_TENANT, tenantId);
  }

  public static String getClusterVariablesGetGlobalUrl(final String variableName) {
    return String.format(URL_CLUSTER_VARIABLES_GET_GLOBAL, variableName);
  }

  public static String getClusterVariablesGetTenantUrl(
      final String tenantId, final String variableName) {
    return String.format(URL_CLUSTER_VARIABLES_GET_TENANT, tenantId, variableName);
  }

  public static String getClusterVariablesSearchUrl() {
    return URL_CLUSTER_VARIABLES_SEARCH;
  }

  public static String getClusterVariablesUpdateGlobalUrl(final String variableName) {
    return String.format(URL_CLUSTER_VARIABLES_UPDATE_GLOBAL, variableName);
  }

  public static String getClusterVariablesUpdateTenantUrl(
      final String tenantId, final String variableName) {
    return String.format(URL_CLUSTER_VARIABLES_UPDATE_TENANT, tenantId, variableName);
  }

  public static String getAuditLogGetUrl(final String auditLogKey) {
    return String.format(URL_AUDIT_LOG_GET, auditLogKey);
  }

  public static String getAuditLogSearchUrl() {
    return String.format(URL_AUDIT_LOG_SEARCH);
  }

  public static String getElementInstanceWaitStateSearchUrl() {
    return URL_ELEMENT_INSTANCE_WAIT_STATE_SEARCH;
  }

  public static String getCorrelatedMessageSubscriptionsSearchUrl() {
    return URL_CORRELATED_MESSAGE_SUBSCRIPTIONS_SEARCH;
  }

  public static String getUserTaskAuditLogSearchUrl(final long userTaskKey) {
    return String.format(URL_USER_TASK_AUDIT_LOG, userTaskKey);
  }

  public static String getProcessDefinitionInstanceStatisticsUrl() {
    return URL_PROCESS_DEFINITION_INSTANCE_STATISTICS;
  }

  public static String getProcessDefinitionInstanceVersionStatisticsUrl() {
    return URL_PROCESS_DEFINITION_INSTANCE_VERSION_STATISTICS;
  }

  public static String getIncidentProcessInstanceStatisticsByErrorUrl() {
    return URL_INCIDENT_PROCESS_INSTANCE_STATISTICS_BY_ERROR;
  }

  public static String getIncidentProcessInstanceStatisticsByDefinitionUrl() {
    return URL_INCIDENT_PROCESS_INSTANCE_STATISTICS_BY_PROCESS_DEFINITION;
  }

  public static String getResourceUrl(final String resourceKey) {
    return String.format(URL_RESOURCE, resourceKey);
  }

  public static String getResourceContentUrl(final String resourceKey) {
    return String.format(URL_RESOURCE_CONTENT, resourceKey);
  }

  public static String getResourceContentBinaryUrl(final String resourceKey) {
    return String.format(URL_RESOURCE_CONTENT_BINARY, resourceKey);
  }

  public static String getGlobalJobStatisticsUrl() {
    return URL_GLOBAL_JOB_STATISTICS;
  }

  public static String getJobTypeStatisticsUrl() {
    return URL_JOB_TYPE_STATISTICS;
  }

  public static String getJobWorkerStatisticsUrl() {
    return URL_JOB_WORKER_STATISTICS;
  }

  public static String getJobTimeSeriesStatisticsUrl() {
    return URL_JOB_TIME_SERIES_STATISTICS;
  }

  public static String getJobErrorStatisticsUrl() {
    return URL_JOB_ERROR_STATISTICS;
  }

  public static String getAgentDefinitionUrl(final long agentDefinitionKey) {
    return String.format(URL_AGENT_DEFINITION, agentDefinitionKey);
  }

  public static String getAgentDefinitionsSearchUrl() {
    return URL_AGENT_DEFINITIONS_SEARCH;
  }

  public static String getAgentInstancesUrl() {
    return URL_AGENT_INSTANCES;
  }

  public static String getAgentInstanceUrl(final long agentInstanceKey) {
    return String.format(URL_AGENT_INSTANCE, agentInstanceKey);
  }

  public static String getAgentHistorySearchUrl(final long agentInstanceKey) {
    return String.format(URL_AGENT_HISTORY_SEARCH, agentInstanceKey);
  }

  public static String getAgentInstancesSearchUrl() {
    return URL_AGENT_INSTANCES_SEARCH;
  }

  public static String getCaseUrl(final long caseKey) {
    return String.format(URL_CASE, caseKey);
  }

  public static String getCasesSearchUrl() {
    return URL_CASES_SEARCH;
  }

  public static String getResourceDeletionUrl(final long resourceKey) {
    return String.format(URL_RESOURCE_DELETION, resourceKey);
  }
}
