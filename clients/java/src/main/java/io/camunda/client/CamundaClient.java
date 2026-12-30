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
package io.camunda.client;

import io.camunda.client.api.ExperimentalApi;
import io.camunda.client.api.command.ActivateAdHocSubProcessActivitiesCommandStep1;
import io.camunda.client.api.command.AddClockCommandStep1;
import io.camunda.client.api.command.AssignClientToGroupCommandStep1;
import io.camunda.client.api.command.AssignClientToTenantCommandStep1;
import io.camunda.client.api.command.AssignGroupToTenantCommandStep1;
import io.camunda.client.api.command.AssignMappingRuleToGroupStep1;
import io.camunda.client.api.command.AssignMappingRuleToTenantCommandStep1;
import io.camunda.client.api.command.AssignProcessInstanceBusinessIdCommandStep1;
import io.camunda.client.api.command.AssignRoleToClientCommandStep1;
import io.camunda.client.api.command.AssignRoleToGroupCommandStep1;
import io.camunda.client.api.command.AssignRoleToMappingRuleCommandStep1;
import io.camunda.client.api.command.AssignRoleToTenantCommandStep1;
import io.camunda.client.api.command.AssignRoleToUserCommandStep1;
import io.camunda.client.api.command.AssignUserTaskCommandStep1;
import io.camunda.client.api.command.AssignUserToGroupCommandStep1;
import io.camunda.client.api.command.AssignUserToTenantCommandStep1;
import io.camunda.client.api.command.BroadcastSignalCommandStep1;
import io.camunda.client.api.command.CancelBatchOperationStep1;
import io.camunda.client.api.command.CancelProcessInstanceCommandStep1;
import io.camunda.client.api.command.CompleteUserTaskCommandStep1;
import io.camunda.client.api.command.CorrelateMessageCommandStep1;
import io.camunda.client.api.command.CreateAgentInstanceCommandStep1;
import io.camunda.client.api.command.CreateAuthorizationCommandStep1;
import io.camunda.client.api.command.CreateBatchOperationCommandStep1;
import io.camunda.client.api.command.CreateDocumentBatchCommandStep1;
import io.camunda.client.api.command.CreateDocumentCommandStep1;
import io.camunda.client.api.command.CreateDocumentLinkCommandStep1;
import io.camunda.client.api.command.CreateGlobalTaskListenerCommandStep1;
import io.camunda.client.api.command.CreateGroupCommandStep1;
import io.camunda.client.api.command.CreateMappingRuleCommandStep1;
import io.camunda.client.api.command.CreateProbeCommandStep1;
import io.camunda.client.api.command.CreateProcessInstanceCommandStep1;
import io.camunda.client.api.command.CreateRoleCommandStep1;
import io.camunda.client.api.command.CreateTenantCommandStep1;
import io.camunda.client.api.command.CreateUserCommandStep1;
import io.camunda.client.api.command.DeleteAuthorizationCommandStep1;
import io.camunda.client.api.command.DeleteDecisionInstanceCommandStep1;
import io.camunda.client.api.command.DeleteDocumentCommandStep1;
import io.camunda.client.api.command.DeleteGlobalTaskListenerCommandStep1;
import io.camunda.client.api.command.DeleteGroupCommandStep1;
import io.camunda.client.api.command.DeleteMappingRuleCommandStep1;
import io.camunda.client.api.command.DeleteProcessInstanceCommandStep1;
import io.camunda.client.api.command.DeleteResourceCommandStep1;
import io.camunda.client.api.command.DeleteRoleCommandStep1;
import io.camunda.client.api.command.DeleteTenantCommandStep1;
import io.camunda.client.api.command.DeleteUserCommandStep1;
import io.camunda.client.api.command.DeployProcessCommandStep1;
import io.camunda.client.api.command.DeployResourceCommandStep1;
import io.camunda.client.api.command.EvaluateConditionalCommandStep1;
import io.camunda.client.api.command.EvaluateDecisionCommandStep1;
import io.camunda.client.api.command.EvaluateExpressionCommandStep1;
import io.camunda.client.api.command.GloballyScopedClusterVariableCreationCommandStep1;
import io.camunda.client.api.command.GloballyScopedClusterVariableDeletionCommandStep1;
import io.camunda.client.api.command.GloballyScopedClusterVariableUpdateCommandStep1;
import io.camunda.client.api.command.ListSecretsCommandStep1;
import io.camunda.client.api.command.LookupUserTaskCommandStep1;
import io.camunda.client.api.command.MigrateProcessInstanceCommandStep1;
import io.camunda.client.api.command.ModifyProcessInstanceCommandStep1;
import io.camunda.client.api.command.PinClockCommandStep1;
import io.camunda.client.api.command.PublishMessageCommandStep1;
import io.camunda.client.api.command.ResetClockCommandStep1;
import io.camunda.client.api.command.ResolveIncidentCommandStep1;
import io.camunda.client.api.command.ResolveProcessInstanceIncidentsCommandStep1;
import io.camunda.client.api.command.ResolveSecretsCommandStep1;
import io.camunda.client.api.command.ResumeBatchOperationStep1;
import io.camunda.client.api.command.ResumeProcessDefinitionCommandStep1;
import io.camunda.client.api.command.ResumeProcessInstanceCommandStep1;
import io.camunda.client.api.command.SetVariablesCommandStep1;
import io.camunda.client.api.command.StatusRequestStep1;
import io.camunda.client.api.command.SuspendBatchOperationStep1;
import io.camunda.client.api.command.SuspendProcessDefinitionCommandStep1;
import io.camunda.client.api.command.SuspendProcessInstanceCommandStep1;
import io.camunda.client.api.command.TenantScopedClusterVariableCreationCommandStep1;
import io.camunda.client.api.command.TenantScopedClusterVariableDeletionCommandStep1;
import io.camunda.client.api.command.TenantScopedClusterVariableUpdateCommandStep1;
import io.camunda.client.api.command.TopologyRequestStep1;
import io.camunda.client.api.command.UnassignClientFromGroupCommandStep1;
import io.camunda.client.api.command.UnassignClientFromTenantCommandStep1;
import io.camunda.client.api.command.UnassignGroupFromTenantCommandStep1;
import io.camunda.client.api.command.UnassignMappingRuleFromGroupStep1;
import io.camunda.client.api.command.UnassignMappingRuleFromTenantCommandStep1;
import io.camunda.client.api.command.UnassignRoleFromClientCommandStep1;
import io.camunda.client.api.command.UnassignRoleFromGroupCommandStep1;
import io.camunda.client.api.command.UnassignRoleFromMappingRuleCommandStep1;
import io.camunda.client.api.command.UnassignRoleFromTenantCommandStep1;
import io.camunda.client.api.command.UnassignRoleFromUserCommandStep1;
import io.camunda.client.api.command.UnassignUserFromGroupCommandStep1;
import io.camunda.client.api.command.UnassignUserFromTenantCommandStep1;
import io.camunda.client.api.command.UnassignUserTaskCommandStep1;
import io.camunda.client.api.command.UpdateAgentInstanceCommandStep1;
import io.camunda.client.api.command.UpdateAuthorizationCommandStep1;
import io.camunda.client.api.command.UpdateGlobalTaskListenerCommandStep1;
import io.camunda.client.api.command.UpdateGroupCommandStep1;
import io.camunda.client.api.command.UpdateJobCommandStep1;
import io.camunda.client.api.command.UpdateJobPriorityCommandStep1;
import io.camunda.client.api.command.UpdateMappingRuleCommandStep1;
import io.camunda.client.api.command.UpdateRetriesJobCommandStep1;
import io.camunda.client.api.command.UpdateRoleCommandStep1;
import io.camunda.client.api.command.UpdateTenantCommandStep1;
import io.camunda.client.api.command.UpdateTimeoutJobCommandStep1;
import io.camunda.client.api.command.UpdateUserCommandStep1;
import io.camunda.client.api.command.UpdateUserTaskCommandStep1;
import io.camunda.client.api.fetch.AgentDefinitionGetRequest;
import io.camunda.client.api.fetch.AgentInstanceGetRequest;
import io.camunda.client.api.fetch.AuditLogGetRequest;
import io.camunda.client.api.fetch.AuthorizationGetRequest;
import io.camunda.client.api.fetch.AuthorizationsSearchRequest;
import io.camunda.client.api.fetch.BatchOperationGetRequest;
import io.camunda.client.api.fetch.CaseGetRequest;
import io.camunda.client.api.fetch.ClockGetRequest;
import io.camunda.client.api.fetch.DecisionDefinitionGetRequest;
import io.camunda.client.api.fetch.DecisionDefinitionGetXmlRequest;
import io.camunda.client.api.fetch.DecisionInstanceGetRequest;
import io.camunda.client.api.fetch.DecisionRequirementsGetRequest;
import io.camunda.client.api.fetch.DecisionRequirementsGetXmlRequest;
import io.camunda.client.api.fetch.DocumentContentGetRequest;
import io.camunda.client.api.fetch.ElementInstanceGetRequest;
import io.camunda.client.api.fetch.FormGetRequest;
import io.camunda.client.api.fetch.GlobalTaskListenerGetRequest;
import io.camunda.client.api.fetch.GloballyScopedClusterVariableGetRequest;
import io.camunda.client.api.fetch.GroupGetRequest;
import io.camunda.client.api.fetch.IncidentGetRequest;
import io.camunda.client.api.fetch.MappingRuleGetRequest;
import io.camunda.client.api.fetch.ProcessDefinitionGetFormRequest;
import io.camunda.client.api.fetch.ProcessDefinitionGetRequest;
import io.camunda.client.api.fetch.ProcessDefinitionGetXmlRequest;
import io.camunda.client.api.fetch.ProcessInstanceGetCallHierarchyRequest;
import io.camunda.client.api.fetch.ProcessInstanceGetRequest;
import io.camunda.client.api.fetch.ResourceContentGetRequest;
import io.camunda.client.api.fetch.ResourceGetRequest;
import io.camunda.client.api.fetch.RoleGetRequest;
import io.camunda.client.api.fetch.RolesSearchRequest;
import io.camunda.client.api.fetch.TenantGetRequest;
import io.camunda.client.api.fetch.TenantScopedClusterVariableGetRequest;
import io.camunda.client.api.fetch.UserGetRequest;
import io.camunda.client.api.fetch.UserTaskGetFormRequest;
import io.camunda.client.api.fetch.UserTaskGetRequest;
import io.camunda.client.api.fetch.VariableGetRequest;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.response.DocumentReferenceResponse;
import io.camunda.client.api.search.request.AgentDefinitionSearchRequest;
import io.camunda.client.api.search.request.AgentInstanceHistorySearchRequest;
import io.camunda.client.api.search.request.AgentInstanceSearchRequest;
import io.camunda.client.api.search.request.AuditLogSearchRequest;
import io.camunda.client.api.search.request.BatchOperationItemSearchRequest;
import io.camunda.client.api.search.request.BatchOperationSearchRequest;
import io.camunda.client.api.search.request.CaseSearchRequest;
import io.camunda.client.api.search.request.ClientsByGroupSearchRequest;
import io.camunda.client.api.search.request.ClientsByRoleSearchRequest;
import io.camunda.client.api.search.request.ClientsByTenantSearchRequest;
import io.camunda.client.api.search.request.ClusterVariableSearchRequest;
import io.camunda.client.api.search.request.CorrelatedMessageSubscriptionSearchRequest;
import io.camunda.client.api.search.request.DecisionDefinitionSearchRequest;
import io.camunda.client.api.search.request.DecisionInstanceSearchRequest;
import io.camunda.client.api.search.request.DecisionRequirementsSearchRequest;
import io.camunda.client.api.search.request.ElementInstanceEffectiveVariableSearchRequest;
import io.camunda.client.api.search.request.ElementInstanceSearchRequest;
import io.camunda.client.api.search.request.ElementInstanceWaitStateSearchRequest;
import io.camunda.client.api.search.request.GlobalTaskListenerSearchRequest;
import io.camunda.client.api.search.request.GroupsByRoleSearchRequest;
import io.camunda.client.api.search.request.GroupsByTenantSearchRequest;
import io.camunda.client.api.search.request.GroupsSearchRequest;
import io.camunda.client.api.search.request.IncidentSearchRequest;
import io.camunda.client.api.search.request.IncidentsByElementInstanceSearchRequest;
import io.camunda.client.api.search.request.IncidentsByProcessInstanceSearchRequest;
import io.camunda.client.api.search.request.JobSearchRequest;
import io.camunda.client.api.search.request.MappingRulesByGroupSearchRequest;
import io.camunda.client.api.search.request.MappingRulesByRoleSearchRequest;
import io.camunda.client.api.search.request.MappingRulesByTenantSearchRequest;
import io.camunda.client.api.search.request.MappingRulesSearchRequest;
import io.camunda.client.api.search.request.MessageSubscriptionSearchRequest;
import io.camunda.client.api.search.request.ProcessDefinitionSearchRequest;
import io.camunda.client.api.search.request.ProcessInstanceSearchRequest;
import io.camunda.client.api.search.request.ProcessInstanceSequenceFlowsRequest;
import io.camunda.client.api.search.request.ResourceSearchRequest;
import io.camunda.client.api.search.request.RolesByGroupSearchRequest;
import io.camunda.client.api.search.request.RolesByTenantSearchRequest;
import io.camunda.client.api.search.request.TenantsSearchRequest;
import io.camunda.client.api.search.request.UserTaskAuditLogSearchRequest;
import io.camunda.client.api.search.request.UserTaskEffectiveVariableSearchRequest;
import io.camunda.client.api.search.request.UserTaskSearchRequest;
import io.camunda.client.api.search.request.UserTaskVariableSearchRequest;
import io.camunda.client.api.search.request.UsersByGroupSearchRequest;
import io.camunda.client.api.search.request.UsersByRoleSearchRequest;
import io.camunda.client.api.search.request.UsersByTenantSearchRequest;
import io.camunda.client.api.search.request.UsersSearchRequest;
import io.camunda.client.api.search.request.VariableSearchRequest;
import io.camunda.client.api.statistics.request.GlobalJobStatisticsRequest;
import io.camunda.client.api.statistics.request.IncidentProcessInstanceStatisticsByDefinitionRequest;
import io.camunda.client.api.statistics.request.IncidentProcessInstanceStatisticsByErrorRequest;
import io.camunda.client.api.statistics.request.JobErrorStatisticsRequest;
import io.camunda.client.api.statistics.request.JobTimeSeriesStatisticsRequest;
import io.camunda.client.api.statistics.request.JobTypeStatisticsRequest;
import io.camunda.client.api.statistics.request.JobWorkerStatisticsRequest;
import io.camunda.client.api.statistics.request.ProcessDefinitionElementStatisticsRequest;
import io.camunda.client.api.statistics.request.ProcessDefinitionInstanceStatisticsRequest;
import io.camunda.client.api.statistics.request.ProcessDefinitionInstanceVersionStatisticsRequest;
import io.camunda.client.api.statistics.request.ProcessDefinitionMessageSubscriptionStatisticsRequest;
import io.camunda.client.api.statistics.request.ProcessInstanceElementStatisticsRequest;
import io.camunda.client.api.statistics.request.ProcessInstanceWaitStateStatisticsRequest;
import io.camunda.client.api.statistics.request.UsageMetricsStatisticsRequest;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.api.worker.JobWorkerBuilderStep1;
import io.camunda.client.api.worker.probe.ProbeWorkerBuilderStep1;
import io.camunda.client.impl.CamundaClientBuilderImpl;
import io.camunda.client.impl.CamundaClientCloudBuilderImpl;
import io.camunda.client.impl.CamundaClientImpl;
import java.time.OffsetDateTime;

/** The client to communicate with a Camunda broker/cluster. */
public interface CamundaClient extends AutoCloseable, JobClient {

  /**
   * @return a new Camunda client with default configuration values. In order to customize
   *     configuration, use the methods {@link #newClientBuilder()} or {@link
   *     #newClient(CamundaClientConfiguration)}. See {@link CamundaClientBuilder} for the
   *     configuration options and default values.
   */
  static CamundaClient newClient() {
    return newClientBuilder().build();
  }

  /**
   * @return a new {@link CamundaClient} using the provided configuration.
   */
  static CamundaClient newClient(final CamundaClientConfiguration configuration) {
    return new CamundaClientImpl(configuration);
  }

  /**
   * @return a builder to configure and create a new {@link CamundaClient}.
   */
  static CamundaClientBuilder newClientBuilder() {
    return new CamundaClientBuilderImpl();
  }

  /**
   * @return a builder to configure and create a new {@link CamundaClient} based on an existing
   *     configuration.
   */
  static CamundaClientBuilder newClientBuilder(final CamundaClientConfiguration configuration) {
    return new CamundaClientBuilderImpl().withConfiguration(configuration);
  }

  /**
   * @return a builder with convenient methods to connect to the Camunda Cloud cluster.
   */
  static CamundaClientCloudBuilderStep1 newCloudClientBuilder() {
    return new CamundaClientCloudBuilderImpl();
  }

  /**
   * Request the current cluster topology. Can be used to inspect which brokers are available at
   * which endpoint and which broker is the leader of which partition.
   *
   * <pre>
   * List&#60;BrokerInfo&#62; brokers = camundaClient
   *  .newTopologyRequest()
   *  .send()
   *  .join()
   *  .getBrokers();
   *
   *  InetSocketAddress address = broker.getSocketAddress();
   *
   *  List&#60;PartitionInfo&#62; partitions = broker.getPartitions();
   * </pre>
   *
   * @return the request where you must call {@code send()}
   */
  TopologyRequestStep1 newTopologyRequest();

  /**
   * Request the current cluster status. Can be used to check whether the cluster can process work,
   * aggregated over all physical tenants.
   *
   * <pre>
   * StatusResponse.Status status = camundaClient
   *  .newStatusRequest()
   *  .send()
   *  .join()
   *  .getStatus();
   * </pre>
   *
   * <p>Being cluster-wide, the status is served outside the per-physical-tenant path. The request
   * therefore fails against a REST address that is a proxy for a tenant-prefixed URL, unless that
   * proxy also forwards the cluster-scoped paths — see {@link
   * CamundaClientBuilder#prefixPhysicalTenantPath(boolean)}.
   *
   * @return the request where you must call {@code send()}
   */
  StatusRequestStep1 newStatusRequest();

  /**
   * @return the client's configuration
   */
  CamundaClientConfiguration getConfiguration();

  @Override
  void close();

  /**
   * Command to deploy new processes.
   *
   * <pre>
   * camundaClient
   *  .newDeployCommand()
   *  .addResourceFile("~/wf/process1.bpmn")
   *  .addResourceFile("~/wf/process2.bpmn")
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   * @deprecated since 8 for removal with 8.1, replaced by {@link
   *     CamundaClient#newDeployResourceCommand()}
   */
  @Deprecated
  DeployProcessCommandStep1 newDeployCommand();

  /**
   * Command to deploy new resources, i.e. BPMN process models and DMN decision models.
   *
   * <pre>
   * camundaClient
   *  .newDeployCommand()
   *  .addResourceFile("~/wf/process1.bpmn")
   *  .addResourceFile("~/wf/process2.bpmn")
   *  .addResourceFile("~/dmn/decision.dmn")
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  DeployResourceCommandStep1 newDeployResourceCommand();

  /**
   * Command to create/start a new instance of a process.
   *
   * <pre>
   * camundaClient
   *  .newCreateInstanceCommand()
   *  .bpmnProcessId("my-process")
   *  .latestVersion()
   *  .variables(json)
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  CreateProcessInstanceCommandStep1 newCreateInstanceCommand();

  /**
   * Command to modify a process instance.
   *
   * <pre>
   *   camundaClient
   *    .newModifyProcessInstanceCommand(processInstanceKey)
   *    .activateElement("element1")
   *    .and()
   *    .activateElement("element2")
   *    .withVariables(globalScopedVariables)
   *    .withVariables(localScopedVariables, "element2")
   *    .and()
   *    .terminateElement("element3")
   *    .send();
   * </pre>
   *
   * @param processInstanceKey the key which identifies the corresponding process instance
   * @return a builder for the command
   */
  ModifyProcessInstanceCommandStep1 newModifyProcessInstanceCommand(long processInstanceKey);

  /**
   * Command to migrate a process instance to a different process definition.
   *
   * <p>The migration command contains a migration plan. Migration plan contains
   * targetProcessDefinitionKey to indicate which process definition to use for the migration.
   * Mapping instructions for the migration describe how to map elements from the source process
   * definition to the target process definition.
   *
   * <p>For example, let's consider we want to migrate process instance with key {@code 1}, target
   * process definition key {@code 2}, a source process definition with a service task with id
   * {@code "task1"} and the target process definition with a service task with id {@code "task2"}.
   * The migration command could be:
   *
   * <pre>{@code
   * {
   *  "processInstanceKey": 1,
   *  "migrationPlan": {
   *   "targetProcessDefinitionKey": 2,
   *   "mappingInstructions": [
   *    {
   *     "sourceElementId": "task1",
   *     "targetElementId": "task2"
   *    }
   *   ]
   *  }
   * }
   * }</pre>
   *
   * <pre>
   *
   * camundaClient
   *  .newMigrateProcessInstanceCommand(1L)
   *  .migrationPlan(2L)
   *  .addMappingInstruction("element1", "element2")
   *  .addMappingInstruction("element3", "element4")
   *  .send();
   * </pre>
   *
   * <pre>
   * final MigrationPlan migrationPlan =
   *         MigrationPlan.newBuilder()
   *             .withTargetProcessDefinitionKey(2L)
   *             .addMappingInstruction("element1", "element2")
   *             .addMappingInstruction("element3", "element4")
   *             .build();
   * camundaClient
   *  .newMigrateProcessInstanceCommand(1L)
   *  .migrationPlan(migrationPlan)
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key which refers to the process instance to migrate
   * @return a builder for the command
   */
  MigrateProcessInstanceCommandStep1 newMigrateProcessInstanceCommand(long processInstanceKey);

  /**
   * Command to assign a business id to an already running process instance.
   *
   * <p>This allows attaching a business id to a process instance that was started without one. The
   * assignment is rejected if the instance already has a different business id, if it is a child
   * instance created by a call activity, or if business id uniqueness is enabled for its process
   * definition.
   *
   * <pre>
   * camundaClient
   *  .newAssignProcessInstanceBusinessIdCommand(processInstanceKey)
   *  .businessId("order-4711")
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key of the process instance to assign the business id to
   * @return a builder for the command
   */
  AssignProcessInstanceBusinessIdCommandStep1 newAssignProcessInstanceBusinessIdCommand(
      long processInstanceKey);

  /**
   * Command to cancel a process instance.
   *
   * <pre>
   * camundaClient
   *  .newCancelInstanceCommand(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key which identifies the corresponding process instance
   * @return a builder for the command
   */
  CancelProcessInstanceCommandStep1 newCancelInstanceCommand(long processInstanceKey);

  /**
   * Command to suspend a process instance.
   *
   * <pre>
   * camundaClient
   *  .newSuspendProcessInstanceCommand(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key which identifies the corresponding process instance
   * @return a builder for the command
   */
  SuspendProcessInstanceCommandStep1 newSuspendProcessInstanceCommand(long processInstanceKey);

  /**
   * Command to resume a process instance.
   *
   * <pre>
   * camundaClient
   *  .newResumeProcessInstanceCommand(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key which identifies the corresponding process instance
   * @return a builder for the command
   */
  ResumeProcessInstanceCommandStep1 newResumeProcessInstanceCommand(long processInstanceKey);

  /**
   * Command to suspend process definitions, so that no new process instances can be created from
   * them.
   *
   * <pre>
   * camundaClient
   *  .newSuspendProcessDefinitionCommand()
   *  .processDefinitionId("my-process")
   *  .version(2)
   *  .includeProcessInstances(true)
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  SuspendProcessDefinitionCommandStep1 newSuspendProcessDefinitionCommand();

  /**
   * Command to resume suspended process definitions, so that process instances can be created from
   * them again.
   *
   * <pre>
   * camundaClient
   *  .newResumeProcessDefinitionCommand()
   *  .processDefinitionKey(processDefinitionKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  ResumeProcessDefinitionCommandStep1 newResumeProcessDefinitionCommand();

  /**
   * Command to delete a process instance history.
   *
   * <pre>
   * camundaClient
   *  .newDeleteProcessInstanceCommand(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key which identifies the corresponding process instance
   * @return a builder for the command
   */
  DeleteProcessInstanceCommandStep1 newDeleteProcessInstanceCommand(long processInstanceKey);

  /**
   * Command to set and/or update the variables of a given flow element (e.g. process instance,
   * task, etc.)
   *
   * <pre>
   * camundaClient
   *  .newSetVariablesCommand(elementInstanceKey)
   *  .variables(json)
   *  .send();
   * </pre>
   *
   * @param elementInstanceKey the key of the element instance to set/update the variables for
   * @return a builder for the command
   */
  SetVariablesCommandStep1 newSetVariablesCommand(long elementInstanceKey);

  /**
   * Command to evaluate a decision.
   *
   * <pre>
   * camundaClient
   *  .newEvaluateDecisionCommand()
   *  .decisionKey("my-decision")
   *  .variables(json)
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  EvaluateDecisionCommandStep1 newEvaluateDecisionCommand();

  /**
   * Command to publish a message which can be correlated to a process instance.
   *
   * <pre>
   * camundaClient
   *  .newPublishMessageCommand()
   *  .messageName("order canceled")
   *  .correlationKey(orderId)
   *  .variables(json)
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  PublishMessageCommandStep1 newPublishMessageCommand();

  /**
   * Command to correlate a message and wait for it to be correlated against a process instance.
   *
   * <pre>
   * camundaClient
   *  .newCorrelateMessageCommand()
   *  .messageName("order canceled")
   *  .correlationKey(orderId)
   *  .variables(json)
   *  .tenantId("tenant")
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  CorrelateMessageCommandStep1 newCorrelateMessageCommand();

  /**
   * Command to broadcast a signal.
   *
   * <pre>
   * camundaClient
   *  .newBroadcastSignalCommand()
   *  .signalName("signal")
   *  .variables(json)
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  BroadcastSignalCommandStep1 newBroadcastSignalCommand();

  /**
   * Command to resolve an existing incident.
   *
   * <pre>
   * camundaClient
   *  .newResolveIncidentCommand(incidentKey)
   *  .send();
   * </pre>
   *
   * @param incidentKey the key of the corresponding incident
   * @return the builder for the command
   */
  ResolveIncidentCommandStep1 newResolveIncidentCommand(long incidentKey);

  /**
   * Command to resolve multiple existing incidents for one process instance.
   *
   * <pre>
   * camundaClient
   *  .newResolveProcessInstanceIncidentsCommand(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @param processInstanceKey the key of the process instance to resolve incidents for
   * @return the builder for the command
   */
  ResolveProcessInstanceIncidentsCommandStep1 newResolveProcessInstanceIncidentsCommand(
      long processInstanceKey);

  /**
   * Command to update the retries of a job.
   *
   * <pre>
   * long jobKey = ..;
   *
   * camundaClient
   *  .newUpdateRetriesCommand(jobKey)
   *  .retries(3)
   *  .send();
   * </pre>
   *
   * <p>If the given retries are greater than zero then this job will be picked up again by a job
   * worker. This will not close a related incident, which still has to be marked as resolved with
   * {@link #newResolveIncidentCommand newResolveIncidentCommand(long incidentKey)} .
   *
   * @param jobKey the key of the job to update
   * @return a builder for the command
   */
  UpdateRetriesJobCommandStep1 newUpdateRetriesCommand(long jobKey);

  /**
   * Command to update the retries of a job.
   *
   * <pre>
   * ActivatedJob job= ..;
   *
   * camundaClient
   *  .newUpdateRetriesCommand(job)
   *  .retries(3)
   *  .send();
   * </pre>
   *
   * <p>If the given retries are greater than zero then this job will be picked up again by a job
   * worker. This will not close a related incident, which still has to be marked as resolved with
   * {@link #newResolveIncidentCommand newResolveIncidentCommand(long incidentKey)} .
   *
   * @param job the activated job
   * @return a builder for the command
   */
  UpdateRetriesJobCommandStep1 newUpdateRetriesCommand(ActivatedJob job);

  /**
   * Command to update the timeout of a job.
   *
   * <pre>
   * long jobKey = ..;
   *
   * camundaClient
   *  .newUpdateTimeoutCommand(jobKey)
   *  .timeout(100)
   *  .send();
   * </pre>
   *
   * <p>Timeout value in millis is used to calculate a new job deadline. This will happen when the
   * command to update the timeline is processed. The timeout value will be added to the current
   * time then.
   *
   * @param jobKey the key of the job to update
   * @return a builder for the command
   */
  UpdateTimeoutJobCommandStep1 newUpdateTimeoutCommand(long jobKey);

  /**
   * Command to update the timeout of a job.
   *
   * <pre>
   * ActivatedJob job= ..;
   *
   * camundaClient
   *  .newUpdateTimeoutCommand(job)
   *  .timeout(100)
   *  .send();
   * </pre>
   *
   * <p>Timeout value in millis is used to calculate a new job deadline. This will happen when the
   * command to update the timeline is processed. The timeout value will be added to the current
   * time then.
   *
   * @param job the activated job
   * @return a builder for the command
   */
  UpdateTimeoutJobCommandStep1 newUpdateTimeoutCommand(ActivatedJob job);

  /**
   * Command to update the priority of a job.
   *
   * <pre>
   * long jobKey = ..;
   *
   * camundaClient
   *  .newUpdateJobPriorityCommand(jobKey)
   *  .priority(5)
   *  .send();
   * </pre>
   *
   * @param jobKey the key of the job to update
   * @return a builder for the command
   */
  UpdateJobPriorityCommandStep1 newUpdateJobPriorityCommand(long jobKey);

  /**
   * Command to update the priority of a job.
   *
   * <pre>
   * ActivatedJob job= ..;
   *
   * camundaClient
   *  .newUpdateJobPriorityCommand(job)
   *  .priority(5)
   *  .send();
   * </pre>
   *
   * @param job the activated job
   * @return a builder for the command
   */
  UpdateJobPriorityCommandStep1 newUpdateJobPriorityCommand(ActivatedJob job);

  /**
   * Registers a new job worker for jobs of a given type.
   *
   * <p>After registration, the broker activates available jobs and assigns them to this worker. It
   * then publishes them to the client. The given worker is called for every received job, works on
   * them and eventually completes them.
   *
   * <pre>
   * JobWorker worker = camundaClient
   *  .newWorker()
   *  .jobType("payment")
   *  .handler(paymentHandler)
   *  .open();
   *
   * ...
   * worker.close();
   * </pre>
   *
   * Example JobHandler implementation:
   *
   * <pre>
   * public final class PaymentHandler implements JobHandler
   * {
   *   &#64;Override
   *   public void handle(JobClient client, JobEvent jobEvent)
   *   {
   *     String json = jobEvent.getVariables();
   *     // modify variables
   *
   *     client
   *      .newCompleteCommand()
   *      .event(jobEvent)
   *      .variables(json)
   *      .send();
   *   }
   * };
   * </pre>
   *
   * @return a builder for the worker registration
   */
  JobWorkerBuilderStep1 newWorker();

  /**
   * Registers a probe worker that answers the probes of its probe IDs (alpha). It polls for all its
   * probe IDs in one request, runs the handler of each probe's probe ID, and sends the answer the
   * handler returns, all over REST.
   *
   * <pre>
   * camundaClient
   *  .newProbeWorker()
   *  .probeId("validate-configuration/io.camunda:aws-credential:1", awsCredentialHandler)
   *  .probeId("validate-configuration/io.camunda:slack:1", slackHandler)
   *  .name("connectors-runtime")
   *  .open();
   * </pre>
   *
   * <p>Probe workers are marked as <strong>experimental</strong> and may undergo changes or
   * improvements in future releases.
   *
   * @return a builder for the worker
   */
  @ExperimentalApi("https://github.com/camunda/camunda/issues/71322")
  ProbeWorkerBuilderStep1 newProbeWorker();

  /**
   * Command to delete a resource.
   *
   * <pre>
   * camundaClient
   *  .newDeleteResourceCommand(resourceKey)
   *  .send();
   * </pre>
   *
   * @param resourceKey the key of the resource
   * @return the builder for the command
   */
  DeleteResourceCommandStep1 newDeleteResourceCommand(long resourceKey);

  /**
   * Command to complete a user task.
   *
   * <pre>
   * long userTaskKey = ..;
   *
   * camundaClient
   *  .newCompleteUserTaskCommand(userTaskKey)
   *  .variables(map)
   *  .send();
   * </pre>
   *
   * <p>If the user task is linked to a process instance then this command will complete the related
   * activity and continue the flow.
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   * <br>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the command
   */
  CompleteUserTaskCommandStep1 newCompleteUserTaskCommand(long userTaskKey);

  /**
   * Command to assign a user task.
   *
   * <pre>
   * long userTaskKey = ..;
   *
   * camundaClient
   *  .newAssignUserTaskCommand(userTaskKey)
   *  .assignee(newAssignee)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   * <br>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the command
   */
  AssignUserTaskCommandStep1 newAssignUserTaskCommand(long userTaskKey);

  /**
   * Command to update a user task.
   *
   * <pre>
   * long userTaskKey = ..;
   *
   * camundaClient
   *  .newUpdateUserTaskCommand(userTaskKey)
   *  .candidateGroups(newCandidateGroups)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   * <br>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the command
   */
  UpdateUserTaskCommandStep1 newUpdateUserTaskCommand(long userTaskKey);

  /**
   * Command to unassign a user task.
   *
   * <pre>
   * long userTaskKey = ..;
   *
   * camundaClient
   *  .newUnassignUserTaskCommand(userTaskKey)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   * <br>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the command
   */
  UnassignUserTaskCommandStep1 newUnassignUserTaskCommand(long userTaskKey);

  /**
   * Command to update the retries and/or the timeout of a job.
   *
   * <pre>
   * JobChangeset changeset= ..;
   *
   * camundaClient
   *  .newUpdateCommand(jobKey)
   *  .update(changeset)
   *  .send();
   * </pre>
   *
   * <p>If the given retries are greater than zero then this job will be picked up again by a job
   * worker. This will not close a related incident, which still has to be marked as resolved with
   * {@link #newResolveIncidentCommand newResolveIncidentCommand(long incidentKey)} .
   *
   * <p>Timeout value in millis is used to calculate a new job deadline. This will happen when the
   * command to update the timeline is processed. The timeout value will be added to the current
   * time then.
   *
   * @param jobKey the key of the job to update
   * @return a builder for the command
   */
  UpdateJobCommandStep1 newUpdateJobCommand(long jobKey);

  /**
   * Command to update the retries and/or the timeout of a job.
   *
   * <pre>
   * ActivatedJob job= ..;
   * JobChangeset changeset= ..;
   *
   * camundaClient
   *  .newUpdateCommand(job)
   *  .update(changeset)
   *  .send();
   * </pre>
   *
   * <p>If the given retries are greater than zero then this job will be picked up again by a job
   * worker. This will not close a related incident, which still has to be marked as resolved with
   * {@link #newResolveIncidentCommand newResolveIncidentCommand(long incidentKey)} .
   *
   * <p>Timeout value in millis is used to calculate a new job deadline. This will happen when the
   * command to update the timeline is processed. The timeout value will be added to the current
   * time then.
   *
   * @param job the activated job
   * @return a builder for the command
   */
  UpdateJobCommandStep1 newUpdateJobCommand(ActivatedJob job);

  /**
   * Command to pin the Zeebe engine's internal clock to a specific time.
   *
   * <p>This method initiates a command to pin the clock to a specified time. You can specify the
   * time using either an epoch timestamp in milliseconds or an {@link java.time.Instant} object.
   *
   * <p>Once pinned, the clock will remain at the specified time and will not advance until another
   * <code>pin</code> or <code>reset</code> command is issued. This is useful for scenarios where
   * you need to simulate process execution at a specific point in time.
   *
   * <p>Example usage:
   *
   * <pre>{@code
   * final long pinnedTime = 1742461285000L; // Thu, Mar 20, 2025 09:01:25 GMT+0000
   * camundaClient
   *  .newPinClockCommand()
   *  .time(pinnedTime)
   *  .send();
   *
   * final Instant futureInstant = Instant.now().plus(Duration.ofDays(7));
   * camundaClient
   *  .newPinClockCommand()
   *  .time(futureInstant)
   *  .send();
   * }</pre>
   *
   * <p>The command is marked as <strong>experimental</strong> and may undergo changes or
   * improvements in future releases.
   *
   * @return a builder for the command that allows setting either a timestamp or an instant
   */
  @ExperimentalApi("https://github.com/camunda/camunda/issues/21647")
  PinClockCommandStep1 newPinClockCommand();

  /**
   * Command to add time to the Zeebe engine's internal clock without pinning it.
   *
   * <p>Unlike a <code>pin</code> command, the clock keeps ticking in real time after the time is
   * added. If the clock is pinned, it stays pinned and moves to the pinned time plus the offset. A
   * negative offset moves the clock backward. Use a <code>reset</code> command to remove all added
   * time.
   *
   * <pre>{@code
   * final OffsetDateTime newEngineTime = camundaClient
   *  .newAddClockCommand()
   *  .offset(Duration.ofHours(1))
   *  .send()
   *  .join()
   *  .getTimestamp();
   * }</pre>
   *
   * <p>The response holds the new time of the clock. The change reaches all partitions shortly
   * after it is accepted.
   *
   * @return a builder for the command
   */
  AddClockCommandStep1 newAddClockCommand();

  /**
   * Command to reset the Zeebe engine's internal clock to the system time.
   *
   * <p>This command allows you to reset the clock to the current system time, effectively undoing
   * any previous <code>pin</code> command that may have set the clock to a specific, static time,
   * and any time added with an <code>add</code> command.
   *
   * <pre>{@code
   * camundaClient
   *  .newResetClockCommand()
   *  .send();
   * }</pre>
   *
   * <p>The command is marked as <strong>experimental</strong> and may undergo changes or
   * improvements in future releases.
   *
   * @return a builder for the command
   */
  @ExperimentalApi("https://github.com/camunda/camunda/issues/21647")
  ResetClockCommandStep1 newResetClockCommand();

  /**
   * Request to get the current time of the Zeebe engine's internal clock.
   *
   * <p>If the clock is pinned, the response holds the pinned time. Otherwise, it holds the time
   * that the engine currently uses. This is useful to check the effect of a <code>pin</code>,
   * <code>add</code>, or <code>reset</code> command.
   *
   * <pre>{@code
   * final OffsetDateTime engineTime = camundaClient
   *  .newClockGetRequest()
   *  .send()
   *  .join()
   *  .getTimestamp();
   * }</pre>
   *
   * <p>A <code>pin</code>, <code>add</code>, or <code>reset</code> command reaches all partitions
   * shortly after it is accepted, so a request sent right after it may still return the previous
   * time.
   *
   * @return a builder for the request
   */
  ClockGetRequest newClockGetRequest();

  /**
   * Gets a process definition by key.
   *
   * <pre>
   *   long processDefinitionKey = ...;
   *
   *   camundaClient
   *   .newProcessDefinitionGetRequest(processDefinitionKey)
   *   .send();
   *   </pre>
   *
   * @param processDefinitionKey the key of the process definition
   * @return a builder for the request to get a process definition
   */
  ProcessDefinitionGetRequest newProcessDefinitionGetRequest(long processDefinitionKey);

  /**
   * Retrieves the XML representation of a process definition.
   *
   * <pre>
   * long processDefinitionKey = ...;
   *
   * camundaClient
   *  .newProcessDefinitionGetXmlRequest(processDefinitionKey)
   *  .send();
   * </pre>
   *
   * @param processDefinitionKey the key of the process definition
   * @return a builder for the request to get the XML of a process definition
   */
  ProcessDefinitionGetXmlRequest newProcessDefinitionGetXmlRequest(long processDefinitionKey);

  /**
   * Retrieves the Form of a process definition.
   *
   * <pre>
   * long processDefinitionKey = ...;
   *
   * camundaClient
   *  .newProcessDefinitionGetFormRequest(processDefinitionKey)
   *  .send();
   * </pre>
   *
   * @param processDefinitionKey the key of the process definition
   * @return a builder for the request to get the Form of process definition
   */
  ProcessDefinitionGetFormRequest newProcessDefinitionGetFormRequest(long processDefinitionKey);

  /**
   * Gets a Form by key.
   *
   * <pre>
   * long formKey = ...;
   *
   * camundaClient
   *  .newFormGetRequest(formKey)
   *  .send();
   * </pre>
   *
   * @param formKey the key of the form
   * @return a builder for the request to get a form
   */
  FormGetRequest newFormGetRequest(long formKey);

  /**
   * Executes a search request to query process definitions.
   *
   * <pre>
   * long processDefinitionKey = ...;
   *
   * camundaClient
   *  .newProcessDefinitionSearchRequest()
   *  .filter((f) -> f.processDefinitionKey(processDefinitionKey))
   *  .sort((s) -> s.name().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the process definition search request
   */
  ProcessDefinitionSearchRequest newProcessDefinitionSearchRequest();

  /**
   * Executes a search request to query deployed resources.
   *
   * <pre>
   * long resourceKey = ...;
   *
   * camundaClient
   *  .newResourceSearchRequest()
   *  .filter((f) -> f.resourceKey(resourceKey))
   *  .sort((s) -> s.resourceName().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the resource search request
   */
  ResourceSearchRequest newResourceSearchRequest();

  /**
   * Executes a search request to query process definition element statistics.
   *
   * <pre>
   * long processDefinitionKey = ...;
   *
   * camundaClient
   *  .newProcessDefinitionElementStatisticsRequest(processDefinitionKey)
   *  .filter((f) -> f.processInstanceKey(processInstanceKey))
   *  .send();
   * </pre>
   *
   * @return a builder for the process definition statistics request
   */
  ProcessDefinitionElementStatisticsRequest newProcessDefinitionElementStatisticsRequest(
      final long processDefinitionKey);

  /**
   * Executes a search request to query process instance element statistics.
   *
   * <pre>
   * long processInstanceKey = ...;
   *
   * camundaClient
   *  .newProcessInstanceElementStatisticsRequest(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the process instance statistics request
   */
  ProcessInstanceElementStatisticsRequest newProcessInstanceElementStatisticsRequest(
      final long processInstanceKey);

  /**
   * Executes a request to query process instance wait state statistics, grouped by element id.
   *
   * <pre>
   * long processInstanceKey = ...;
   *
   * camundaClient
   *  .newProcessInstanceWaitStateStatisticsRequest(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the process instance wait state statistics request
   */
  ProcessInstanceWaitStateStatisticsRequest newProcessInstanceWaitStateStatisticsRequest(
      final long processInstanceKey);

  /**
   * Executes a search request to query process definition message subscription statistics.
   *
   * <pre>
   * camundaClient
   *  .newProcessDefinitionMessageSubscriptionStatisticsRequest()
   *  .send();
   * </pre>
   *
   * @return a builder for the process definition message subscription statistics request
   */
  ProcessDefinitionMessageSubscriptionStatisticsRequest
      newProcessDefinitionMessageSubscriptionStatisticsRequest();

  /**
   * Executes a search request to query usage metrics statistics.
   *
   * <pre>
   * camundaClient
   *  .newUsageMetricsRequest(OffsetDateTime.now().minusYears(1), OffsetDateTime.now())
   *  .withTenants(true)
   *  .send();
   * </pre>
   *
   * @return a builder for the usage metrics statistics request
   */
  UsageMetricsStatisticsRequest newUsageMetricsRequest(
      final OffsetDateTime startTime, final OffsetDateTime endTime);

  /**
   * Executes a request to query global job statistics.
   *
   * <pre>
   * camundaClient
   *  .newGlobalJobStatisticsRequest(OffsetDateTime.now().minusDays(1), OffsetDateTime.now())
   *  .jobType("myJobType")
   *  .send();
   * </pre>
   *
   * @param from the start of the time range (inclusive)
   * @param to the end of the time range (inclusive)
   * @return a builder for the global job statistics request
   */
  GlobalJobStatisticsRequest newGlobalJobStatisticsRequest(
      final OffsetDateTime from, final OffsetDateTime to);

  /**
   * Executes a request to query job statistics grouped by job type.
   *
   * <pre>
   * camundaClient
   *  .newJobTypeStatisticsRequest(OffsetDateTime.now().minusDays(1), OffsetDateTime.now())
   *  .filter(f -&gt; f.jobType(jt -&gt; jt.like("fetch-*")))
   *  .send();
   * </pre>
   *
   * @param from the start of the time range (inclusive)
   * @param to the end of the time range (inclusive)
   * @return a builder for the job type statistics request
   */
  JobTypeStatisticsRequest newJobTypeStatisticsRequest(
      final OffsetDateTime from, final OffsetDateTime to);

  /**
   * Executes a request to query job statistics grouped by worker for a specific job type.
   *
   * <pre>
   * camundaClient
   *  .newJobWorkerStatisticsRequest(OffsetDateTime.now().minusDays(1), OffsetDateTime.now(), "fetch-customer-data")
   *  .send();
   * </pre>
   *
   * @param from the start of the time range (inclusive)
   * @param to the end of the time range (inclusive)
   * @param jobType the job type to return worker statistics for
   * @return a builder for the job worker statistics request
   */
  JobWorkerStatisticsRequest newJobWorkerStatisticsRequest(
      final OffsetDateTime from, final OffsetDateTime to, final String jobType);

  /**
   * Executes a request to query time-bucketed job metrics for a specific job type.
   *
   * <pre>
   * camundaClient
   *  .newJobTimeSeriesStatisticsRequest(OffsetDateTime.now().minusDays(1), OffsetDateTime.now(), "fetch-customer-data")
   *  .resolution(Duration.ofMinutes(1))
   *  .send();
   * </pre>
   *
   * @param from the start of the time range (inclusive)
   * @param to the end of the time range (inclusive)
   * @param jobType the job type to return time-series metrics for
   * @return a builder for the job time-series statistics request
   */
  JobTimeSeriesStatisticsRequest newJobTimeSeriesStatisticsRequest(
      final OffsetDateTime from, final OffsetDateTime to, final String jobType);

  /**
   * Executes a request to query per-error job metrics for a specific job type. Supports optional
   * errorCode / errorMessage filters.
   *
   * <pre>
   * camundaClient
   *  .newJobErrorStatisticsRequest(OffsetDateTime.now().minusDays(1), OffsetDateTime.now(), "fetch-customer-data")
   *  .filter(f -&gt; f.errorCode(c -&gt; c.like("UNHANDLED_*")))
   *  .send();
   * </pre>
   *
   * @param from the start of the time range (inclusive)
   * @param to the end of the time range (inclusive)
   * @param jobType the job type to return error metrics for
   * @return a builder for the job error statistics request
   */
  JobErrorStatisticsRequest newJobErrorStatisticsRequest(
      final OffsetDateTime from, final OffsetDateTime to, final String jobType);

  /**
   * Executes a search request to query process instance sequence flows.
   *
   * <pre>
   * long processInstanceKey = ...;
   *
   * camundaClient
   *  .newProcessInstanceSequenceFlowsRequest(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the process instance sequence flows request
   */
  ProcessInstanceSequenceFlowsRequest newProcessInstanceSequenceFlowsRequest(
      final long processInstanceKey);

  /**
   * Retrieves a process instance by key.
   *
   * <pre>
   * long processInstanceKey = ...;
   *
   * camundaClient
   *  .newProcessInstanceGetRequest(processInstanceKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the request to get a process instance
   */
  ProcessInstanceGetRequest newProcessInstanceGetRequest(long processInstanceKey);

  /**
   * Executes a search request to query process instances.
   *
   * <pre>
   * long processInstanceKey = ...;
   *
   * camundaClient
   *  .newProcessInstanceSearchRequest()
   *  .filter((f) -> f.processInstanceKeys(processInstanceKey))
   *  .sort((s) -> s.startDate().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the process instance search request
   */
  ProcessInstanceSearchRequest newProcessInstanceSearchRequest();

  /**
   * Executes a search request to query element instances.
   *
   * <pre>
   * long elementInstanceKey = ...;
   *
   * camundaClient
   *  .newElementInstanceSearchRequest()
   *  .filter((f) -> f.processInstanceKeys(processInstanceKey))
   *  .sort((s) -> s.elementName().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the process instance search request
   */
  ElementInstanceSearchRequest newElementInstanceSearchRequest();

  /**
   * Gets a element instance by key.
   *
   * <pre>
   *   long elementInstanceKey = ...;
   *
   *   camundaClient
   *   .newElementInstanceGetRequest(elementInstanceKey)
   *   .send();
   *   </pre>
   *
   * @param elementInstanceKey the key of the element instance
   * @return a builder for the request to get a element instance
   */
  ElementInstanceGetRequest newElementInstanceGetRequest(long elementInstanceKey);

  /**
   * Command to activate activities within an activated ad-hoc sub-process.
   *
   * <pre>
   *   camundaClient
   *    .newActivateAdHocSubProcessActivitiesCommand(adHocSubProcessInstanceKey)
   *    .activateElement("A")
   *    .activateElements("B", "C")
   *    .activateElements(Arrays.asList("D", "E"))
   *    .send();
   * </pre>
   *
   * @param adHocSubProcessInstanceKey the key which identifies the corresponding ad-hoc sub-process
   *     instance
   * @return a builder for the command
   */
  ActivateAdHocSubProcessActivitiesCommandStep1 newActivateAdHocSubProcessActivitiesCommand(
      String adHocSubProcessInstanceKey);

  /**
   * Executes a search request to query user tasks.
   *
   * <pre>
   * camundaClient
   *  .newUserTaskSearchRequest()
   *  .filter((f) -> f.userTaskKey(userTaskKey))
   *  .sort((s) -> s.creationDate().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the user task search request
   */
  UserTaskSearchRequest newUserTaskSearchRequest();

  /**
   * Executes a search request to query Decision Requirements.
   *
   * <pre>
   *   camundaClient
   *   .newDecisionRequirementsSearchRequest()
   *   .filter((f) -> f.decisionRequirementsKey(decisionRequirementsKey))
   *   .sort((s) -> s.version().asc())
   *   .page((p) -> p.limit(100))
   *   .send();
   *   </pre>
   *
   * @return a builder for the decision requirements search request
   */
  DecisionRequirementsSearchRequest newDecisionRequirementsSearchRequest();

  /**
   * Executes a search request to query decision definitions.
   *
   * <pre>
   * long decisionDefinitionKey = ...;
   *
   * camundaClient
   *  .newDecisionDefinitionQuery()
   *  .filter((f) -> f.decisionKey(decisionDefinitionKey))
   *  .sort((s) -> s.dmnDecisionName().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the decision definition search request
   */
  DecisionDefinitionSearchRequest newDecisionDefinitionSearchRequest();

  /**
   * Gets a decision definition by key.
   *
   * <pre>
   *   long decisionDefinitionKey = ...;
   *
   *   camundaClient
   *   .newDecisionDefinitionGetRequest(decisionDefinitionKey)
   *   .send();
   *   </pre>
   *
   * @param decisionDefinitionKey the key of the decision definition
   * @return a builder for the request to get a decision definition
   */
  DecisionDefinitionGetRequest newDecisionDefinitionGetRequest(long decisionDefinitionKey);

  /**
   * Retrieves the XML representation of a decision definition.
   *
   * <pre>
   * long decisionDefinitionKey = ...;
   *
   * camundaClient
   *  .newDecisionDefinitionGetXmlRequest(decisionDefinitionKey)
   *  .send();
   * </pre>
   *
   * @param decisionDefinitionKey the key of the decision definition
   * @return a builder for the request to get the XML of a decision definition
   */
  DecisionDefinitionGetXmlRequest newDecisionDefinitionGetXmlRequest(long decisionDefinitionKey);

  /**
   * Executes a search request to query decision instances.
   *
   * <pre>
   * long decisionInstanceKey = ...;
   *
   * camundaClient
   *  .newDecisionInstanceSearchRequest()
   *  .filter((f) -> f.decisionInstanceKey(decisionInstanceKey))
   *  .sort((s) -> s.decisionInstanceKey().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the decision instance search request
   */
  DecisionInstanceSearchRequest newDecisionInstanceSearchRequest();

  /**
   * Retrieves a decision instance by id.
   *
   * <pre>
   * String decisionInstanceId = ...;
   *
   * camundaClient
   * .newDecisionInstanceGetQuery(decisionInstanceId)
   * .send();
   * </pre>
   *
   * @param decisionInstanceId the id of the decision instance to fetch
   * @return a builder for the request to get a decision instance
   */
  DecisionInstanceGetRequest newDecisionInstanceGetRequest(String decisionInstanceId);

  /**
   * Command to delete a decision instance history.
   *
   * <pre>
   * camundaClient
   *  .newDeleteDecisionInstanceCommand(decisionEvaluationKey)
   *  .send();
   * </pre>
   *
   * @param decisionEvaluationKey the key which identifies the corresponding decision evaluation
   * @return a builder for the command
   */
  DeleteDecisionInstanceCommandStep1 newDeleteDecisionInstanceCommand(long decisionEvaluationKey);

  /**
   * Executes a search request to query incidents.
   *
   * <pre>
   * long processInstanceKey = ...;
   *
   * camundaClient
   *  .newIncidentSearchRequest()
   *  .filter((f) -> f.processInstanceKey(processInstanceKey))
   *  .sort((s) -> s.processDefinitionKey().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the incident search request
   */
  IncidentSearchRequest newIncidentSearchRequest();

  /**
   * Gets an incident by key.
   *
   * <pre>
   *   long incidentKey = ...;
   *
   *   camundaClient
   *   .newIncidentGetRequest(incidentKey)
   *   .send();
   *   </pre>
   *
   * @param incidentKey the key of the incident
   * @return a builder for the request to get an incident
   */
  IncidentGetRequest newIncidentGetRequest(long incidentKey);

  /**
   * Command to create a role.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newRoleCreateCommand()
   *  .roleId("roleId")
   *  .name(name)
   *  .description("description")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  CreateRoleCommandStep1 newCreateRoleCommand();

  /**
   * Request to get a role by role ID.
   *
   * <pre>
   *
   * camundaClient
   *  .newRoleGetRequest("roleId")
   *  .send();
   * </pre>
   *
   * @param roleId the ID of the role
   * @return a builder for the request to get a role
   */
  RoleGetRequest newRoleGetRequest(String roleId);

  /**
   * Executes a search request to query roles.
   *
   * <pre>
   *
   * camundaClient
   *  .newRolesSearchRequest()
   *  .filter((f) -> f.name("roleName"))
   *  .sort((s) -> s.name().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the roles search request
   */
  RolesSearchRequest newRolesSearchRequest();

  /**
   * Command to update a role.
   *
   * <pre>
   * camundaClient
   *  .newUpdateRoleCommand("roleId")
   *  .name("name")
   *  .description("description")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  UpdateRoleCommandStep1 newUpdateRoleCommand(String roleId);

  /**
   * Command to assign a role to a mapping rule.
   *
   * <pre>
   *
   * camundaClient
   *  .newAssignRoleToMappingRuleCommand()
   *  .roleId("roleId")
   *  .mappingRuleId("mappingRuleId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the assign role to mapping rule command
   */
  AssignRoleToMappingRuleCommandStep1 newAssignRoleToMappingRuleCommand();

  /**
   * Command to delete a role by role ID.
   *
   * <pre>
   *
   * camundaClient
   *  .newDeleteRoleCommand("roleId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  DeleteRoleCommandStep1 newDeleteRoleCommand(String roleId);

  /**
   * Command to assign a role to a group.
   *
   * <pre>
   *
   * camundaClient
   *  .newAssignRoleToGroupCommand()
   *  .roleId("roleId")
   *  .groupId("groupId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the assign role to group command
   */
  AssignRoleToGroupCommandStep1 newAssignRoleToGroupCommand();

  /**
   * Command to assign a role to a client.
   *
   * <pre>
   *
   * camundaClient
   *  .newAssignRoleToClientCommand()
   *  .roleId("roleId")
   *  .clientId("clientId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the assign role to client command
   */
  AssignRoleToClientCommandStep1 newAssignRoleToClientCommand();

  /**
   * Executes a search request to query clients by role.
   *
   * <pre>
   * camundaClient
   *   .newClientsByRoleSearchRequest("roleId")
   *   .sort((s) -> s.clientId().asc())
   *   .page((p) -> p.limit(100))
   *   .send();
   * </pre>
   *
   * @param roleId the ID of the role
   * @return a builder for the clients by role search request
   */
  ClientsByRoleSearchRequest newClientsByRoleSearchRequest(String roleId);

  /**
   * Executes a search request to query clients by group.
   *
   * <pre>
   * camundaClient
   *   .newClientsByGroupSearchRequest("groupId")
   *   .sort((s) -> s.clientId().asc())
   *   .page((p) -> p.limit(100))
   *   .send();
   * </pre>
   *
   * @param groupId the ID of the group
   * @return a builder for the clients by group search request
   */
  ClientsByGroupSearchRequest newClientsByGroupSearchRequest(String groupId);

  /**
   * Executes a search request to query clients by tenant.
   *
   * <pre>
   * camundaClient
   *   .newClientsByTenantSearchRequest("tenantId")
   *   .sort((s) -> s.clientId().asc())
   *   .page((p) -> p.limit(100))
   *   .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant
   * @return a builder for the clients by tenant search request
   */
  ClientsByTenantSearchRequest newClientsByTenantSearchRequest(String tenantId);

  /**
   * Command to assign a role to a tenant.
   *
   * <pre>
   * camundaClient
   *  .newAssignRoleToTenantCommand()
   *  .roleId("roleId")
   *  .tenantId("tenantId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP.
   *
   * @return a builder for the assign role to tenant command
   */
  AssignRoleToTenantCommandStep1 newAssignRoleToTenantCommand();

  /**
   * Command to unassign a role from a tenant.
   *
   * <pre>
   * camundaClient
   *  .newUnassignRoleFromTenantCommand()
   *  .roleId("roleId")
   *  .tenantId("tenantId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP.
   *
   * @return a builder for the unassign role from tenant command
   */
  UnassignRoleFromTenantCommandStep1 newUnassignRoleFromTenantCommand();

  /**
   * Executes a search request to query roles assigned to a specific tenant.
   *
   * <pre>
   * camundaClient
   *  .newRolesByTenantSearchRequest("tenantId")
   *  .filter((f) -> f.name("admin"))
   *  .sort((s) -> s.name().asc())
   *  .page((p) -> p.limit(50))
   *  .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant
   * @return a builder for the roles by tenant search request
   */
  RolesByTenantSearchRequest newRolesByTenantSearchRequest(String tenantId);

  /**
   * Command to unassign a role from a group.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUnassignRoleFromGroupCommand()
   *   .roleId("roleId")
   *   .groupId("groupId")
   *   .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the unassign role from group command
   */
  UnassignRoleFromGroupCommandStep1 newUnassignRoleFromGroupCommand();

  /**
   * Command to unassign a role from a mapping rule.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUnassignRoleFromMappingRuleCommand()
   *   .roleId("roleId")
   *   .mappingRuleId("mappingRuleId")
   *   .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the unassign role from mapping rule command
   */
  UnassignRoleFromMappingRuleCommandStep1 newUnassignRoleFromMappingRuleCommand();

  /**
   * Command to unassign a role from a client.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUnassignRoleFromClientCommand()
   *   .roleId("roleId")
   *   .clientId("clientId")
   *   .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the unassign role from client command
   */
  UnassignRoleFromClientCommandStep1 newUnassignRoleFromClientCommand();

  /**
   * Command to assign a role to a user.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newAssignRoleToUserCommand()
   *   .roleId("roleId")
   *   .username("username")
   *   .send();
   * </pre>
   *
   * @return a builder for the assign role to user command
   */
  AssignRoleToUserCommandStep1 newAssignRoleToUserCommand();

  /**
   * Command to unassign a role from a user.
   *
   * <pre>
   * camundaClient
   *   .newUnassignRoleFromUserCommand()
   *   .roleId("roleId")
   *   .username("username")
   *   .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC.
   *
   * @return a builder for the unassign role from user command
   */
  UnassignRoleFromUserCommandStep1 newUnassignRoleFromUserCommand();

  /**
   * Executes a search request to query users by role.
   *
   * <pre>
   * camundaClient
   *  .newUsersByRoleSearchRequest("roleId")
   *  .sort((s) -> s.username().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @param roleId the ID of the role
   * @return a builder for the users by role search request
   */
  UsersByRoleSearchRequest newUsersByRoleSearchRequest(String roleId);

  /**
   * Executes a search request to query users assigned to a tenant.
   *
   * <pre>
   * camundaClient
   *  .newUsersByTenantSearchRequest("tenantId")
   *  .sort((s) -> s.username().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant
   * @return a builder for the users by tenant search request
   */
  UsersByTenantSearchRequest newUsersByTenantSearchRequest(String tenantId);

  /**
   * Executes a search request to query users.
   *
   * <pre>
   *
   * camundaClient
   *  .newUsersSearchRequest()
   *  .filter((f) -> f.username("userName"))
   *  .sort((s) -> s.username().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the users search request
   */
  UsersSearchRequest newUsersSearchRequest();

  /**
   * Command to create a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newCreateGroupCommand()
   *  .groupId("groupId")
   *  .name("name")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  CreateGroupCommandStep1 newCreateGroupCommand();

  /**
   * Command to update a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newUpdateGroupCommand("groupId")
   *  .name("name")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  UpdateGroupCommandStep1 newUpdateGroupCommand(String groupId);

  /**
   * Command to delete a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newDeleteGroupCommand("groupId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  DeleteGroupCommandStep1 newDeleteGroupCommand(String groupId);

  /**
   * Command to delete a mapping rule.
   *
   * <pre>
   * camundaClient
   *  .newDeleteMappingRuleCommand("mappingRuleId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @param mappingRuleId the ID of the mapping rule to delete
   * @return a builder for the command
   */
  DeleteMappingRuleCommandStep1 newDeleteMappingRuleCommand(String mappingRuleId);

  /**
   * Request to get a mapping rule by mapping rule ID.
   *
   * <pre>
   *
   * camundaClient
   *  .newMappingRuleGetRequest("mappingRuleId")
   *  .send();
   * </pre>
   *
   * @param mappingRuleId the ID of the mapping rule
   * @return a builder for the request to get a mapping rule
   */
  MappingRuleGetRequest newMappingRuleGetRequest(String mappingRuleId);

  /**
   * Command to assign a user to a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newAssignUserToGroupCommand()
   *  .username("username")
   *  .groupId("groupId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  AssignUserToGroupCommandStep1 newAssignUserToGroupCommand();

  /**
   * Command to unassign a user from a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newUnassignUserFromGroupCommand()
   *  .username("username")
   *  .groupId("groupId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  UnassignUserFromGroupCommandStep1 newUnassignUserFromGroupCommand();

  /**
   * Command to create a user.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newCreateUserCommand()
   *  .username(username)
   *  .email(email)
   *  .name(name)
   *  .password(password)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  CreateUserCommandStep1 newCreateUserCommand();

  /**
   * Command to delete a user by username
   *
   * <pre>
   *
   * camundaClient
   *  .newDeleteUserCommand("username")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  DeleteUserCommandStep1 newDeleteUserCommand(String username);

  /**
   * Command to update a user.
   *
   * <pre>
   * camundaClient
   *  .newUpdateUserCommand("username")
   *  .name("name")
   *  .email("email@email.com")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  UpdateUserCommandStep1 newUpdateUserCommand(String username);

  /**
   * Request to get a user by username.
   *
   * <pre>
   *
   * camundaClient
   *  .newUserGetRequest("username")
   *  .send();
   * </pre>
   *
   * @param username the username of the user
   * @return a builder for the request to get a user
   */
  UserGetRequest newUserGetRequest(String username);

  /**
   * Command to create a mapping rule.
   *
   * <pre>
   * camundaClient
   *  .newCreateMappingRuleCommand()
   *  .claimName(claimName)
   *  .claimValue(claimValue)
   *  .mappingRuleId(mappingRuleId)
   *  .name(name)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   * <br>
   *
   * @return a builder for the command
   */
  CreateMappingRuleCommandStep1 newCreateMappingRuleCommand();

  /**
   * Command to update a mapping rule.
   *
   * <pre>
   * camundaClient
   *  .newUpdateMappingRule("mappingRuleId")
   *  .name("name")
   *  .claimName("claim name")
   *  .claimValue("claim value")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  UpdateMappingRuleCommandStep1 newUpdateMappingRuleCommand(String mappingRuleId);

  /**
   * Retrieves the XML representation of a decision requirements.
   *
   * <pre>
   * long decisionRequirementsKey = ...;
   *
   * camundaClient
   *  .newDecisionRequirementsGetXmlRequest(decisionRequirementsKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the request to get the XML of a decision definition
   */
  DecisionRequirementsGetXmlRequest newDecisionRequirementsGetXmlRequest(
      long decisionRequirementsKey);

  /**
   * Gets a decision requirements by key.
   *
   * <pre>
   *   long decisionRequirementsKey = ...;
   *
   *   camundaClient
   *   .newDecisionRequirementsGetRequest(decisionRequirementsKey)
   *   .send();
   *   </pre>
   *
   * @param decisionRequirementsKey the key of the decision requirements
   * @return a builder for the request to get a decision requirements
   */
  DecisionRequirementsGetRequest newDecisionRequirementsGetRequest(long decisionRequirementsKey);

  /**
   * Gets a user task form by key.
   *
   * <pre>
   *   long userTaskKey = ...;
   *
   *   camundaClient
   *   .newUserTaskGetFormRequest(userTaskKey)
   *   .send();
   *   </pre>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the request to get a user task form
   */
  UserTaskGetFormRequest newUserTaskGetFormRequest(long userTaskKey);

  /**
   * Gets a User Task by key.
   *
   * <pre>
   *   long userTaskKey = ...;
   *
   *   camundaClient
   *   .newUserTaskGetRequest(userTaskKey)
   *   .send();
   *   </pre>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the request to get a user task
   */
  UserTaskGetRequest newUserTaskGetRequest(long userTaskKey);

  /**
   * Command to look up an active user task together with the variables visible to it, read from the
   * engine's state instead of the secondary storage.
   *
   * <pre>
   * long userTaskKey = ...;
   *
   * LookupUserTaskResponse userTask = camundaClient
   *  .newLookupUserTaskCommand(userTaskKey)
   *  .fetchVariables("recommendation", "applicant")
   *  .send()
   *  .join();
   * </pre>
   *
   * <p>Unlike {@link #newUserTaskGetRequest(long)}, the task and its variables reflect every
   * command the engine has already processed, for example the completion of a previous task, and
   * are consistent with each other. Only active tasks can be looked up: a completed or canceled
   * task is not found, use {@link #newUserTaskGetRequest(long)} or the user task search for those.
   * Each lookup is processed by the engine, so use it when a task is opened, not for polling.
   *
   * <p>The response includes the task's lifecycle state: while a change to the task is in progress,
   * the task fields and variables are the ones from before the change.
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the command
   */
  LookupUserTaskCommandStep1 newLookupUserTaskCommand(long userTaskKey);

  /**
   * Executes a search request to query variables.
   *
   * <pre>
   * camundaClient
   *  .newVariableSearchRequest()
   *  .filter((f) -> f.variableKey(variableKey))
   *  .sort((s) -> s.value().asc())
   *  .page((p) -> p.limit(100))
   *  .withFullValues()
   *  .send();
   * </pre>
   *
   * @return a builder for the variable search request
   */
  VariableSearchRequest newVariableSearchRequest();

  /**
   * Gets a variable by key.
   *
   * <pre>
   *   long variableKey = ...;
   *
   *  camundaClient
   * .newVariableGetRequest(variableKey)
   * .send();
   * </pre>
   *
   * @param variableKey the key of the variable
   * @return a builder for the request to get a variable
   */
  VariableGetRequest newVariableGetRequest(long variableKey);

  /**
   * Creates a request to create a new globally-scoped cluster variable.
   *
   * <pre>
   *   camundaClient
   *       .newGloballyScopedClusterVariableCreateRequest()
   *       .create("myVariable", "myValue")
   *       .send();
   * </pre>
   *
   * @return a builder for creating a globally-scoped cluster variable
   */
  GloballyScopedClusterVariableCreationCommandStep1 newGloballyScopedClusterVariableCreateRequest();

  /**
   * Creates a request to create a new tenant-scoped cluster variable.
   *
   * <pre>
   *   camundaClient
   *       .newTenantScopedClusterVariableCreateRequest("my-tenant-id")
   *       .create("myVariable", "myValue")
   *       .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant for which the variable is scoped
   * @return a builder for creating a tenant-scoped cluster variable
   */
  TenantScopedClusterVariableCreationCommandStep1 newTenantScopedClusterVariableCreateRequest(
      String tenantId);

  /**
   * Creates a request to update a globally-scoped cluster variable.
   *
   * <pre>
   *   camundaClient
   *       .newGloballyScopedClusterVariableUpdateRequest()
   *       .update("myVariable", "newValue")
   *       .send();
   * </pre>
   *
   * @return a builder for updating a globally-scoped cluster variable
   */
  GloballyScopedClusterVariableUpdateCommandStep1 newGloballyScopedClusterVariableUpdateRequest();

  /**
   * Creates a request to update a tenant-scoped cluster variable.
   *
   * <pre>
   *   camundaClient
   *       .newTenantScopedClusterVariableUpdateRequest("my-tenant-id")
   *       .update("myVariable", "newValue")
   *       .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant for which the variable is scoped
   * @return a builder for updating a tenant-scoped cluster variable
   */
  TenantScopedClusterVariableUpdateCommandStep1 newTenantScopedClusterVariableUpdateRequest(
      String tenantId);

  /**
   * Creates a request to delete a globally-scoped cluster variable.
   *
   * <pre>
   *   camundaClient
   *       .newGloballyScopedClusterVariableDeleteRequest()
   *       .delete("myVariable")
   *       .send();
   * </pre>
   *
   * @return a builder for deleting a globally-scoped cluster variable
   */
  GloballyScopedClusterVariableDeletionCommandStep1 newGloballyScopedClusterVariableDeleteRequest();

  /**
   * Creates a request to delete a tenant-scoped cluster variable.
   *
   * <pre>
   *   camundaClient
   *       .newTenantScopedClusterVariableDeleteRequest("my-tenant-id")
   *       .delete("myVariable")
   *       .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant for which the variable is scoped
   * @return a builder for deleting a tenant-scoped cluster variable
   */
  TenantScopedClusterVariableDeletionCommandStep1 newTenantScopedClusterVariableDeleteRequest(
      String tenantId);

  /**
   * Creates a request to fetch a globally-scoped cluster variable by name.
   *
   * <pre>
   *   camundaClient
   *       .newGloballyScopedClusterVariableGetRequest()
   *       .withName("myVariable")
   *       .send();
   * </pre>
   *
   * @return a builder for fetching a globally-scoped cluster variable
   */
  GloballyScopedClusterVariableGetRequest newGloballyScopedClusterVariableGetRequest();

  /**
   * Creates a request to fetch a tenant-scoped cluster variable by name.
   *
   * <pre>
   *   camundaClient
   *       .newTenantScopedClusterVariableGetRequest("my-tenant-id")
   *       .withName("myVariable")
   *       .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant for which the variable is scoped
   * @return a builder for fetching a tenant-scoped cluster variable
   */
  TenantScopedClusterVariableGetRequest newTenantScopedClusterVariableGetRequest(String tenantId);

  /**
   * Creates a request to search for cluster variables.
   *
   * <p>Cluster variables can be searched with filtering and sorting capabilities:
   *
   * <pre>
   *   camundaClient
   *       .newClusterVariableSearchRequest()
   *       .filter(f -> f.scope(ClusterVariableScope.GLOBAL))
   *       .sort(s -> s.name().asc())
   *       .send();
   *
   *   // or for tenant-scoped variables
   *   camundaClient
   *       .newClusterVariableSearchRequest()
   *       .filter(f -> f.scope(ClusterVariableScope.TENANT).tenantId("my-tenant-id"))
   *       .send();
   * </pre>
   *
   * @return a builder for searching cluster variables
   */
  ClusterVariableSearchRequest newClusterVariableSearchRequest();

  /**
   * Executes a search request to query variables related to a user task.
   *
   * <pre>
   *   long userTaskKey = ...;
   *
   *  camundaClient
   *   .newUserTaskVariableSearchRequest(userTaskKey)
   *   .sort((s) -> s.value().asc())
   *   .page((p) -> p.limit(100))
   *   .withFullValues()
   *   .send();
   * </pre>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the user task variable search request
   */
  UserTaskVariableSearchRequest newUserTaskVariableSearchRequest(long userTaskKey);

  /**
   * Executes a search request to query effective variables related to a user task. Returns
   * deduplicated variables where the innermost scope wins when the same variable name exists at
   * multiple scope levels.
   *
   * <pre>
   *   long userTaskKey = ...;
   *
   *  camundaClient
   *   .newUserTaskEffectiveVariableSearchRequest(userTaskKey)
   *   .sort((s) -> s.value().asc())
   *   .page((p) -> p.limit(100))
   *   .withFullValues()
   *   .send();
   * </pre>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the user task effective variable search request
   */
  UserTaskEffectiveVariableSearchRequest newUserTaskEffectiveVariableSearchRequest(
      long userTaskKey);

  /**
   * Command to create a document.
   *
   * <pre>
   *   camundaClient
   *   .newCreateDocumentCommand()
   *   .content(inputStream)
   *   .fileName("file.txt")
   *   .timeToLive(Duration.ofDays(1))
   *   .send();
   * </pre>
   *
   * @return a builder for the command
   */
  CreateDocumentCommandStep1 newCreateDocumentCommand();

  /**
   * Command to create a batch of documents. Unlike {@link #newCreateDocumentCommand()}, this
   * command allows you to create multiple documents in a single request. This can be more efficient
   * than creating each document individually, however, there are multiple limitations to consider.
   * <br>
   * <br>
   * <strong>Limitations:</strong>
   *
   * <ul>
   *   <li>The gateway does not guarantee the atomicity of the batch operation. If the gateway
   *       receives the batch but fails to create one or more documents, it will not roll back the
   *       operation. This means that some documents may be created while others are not. The client
   *       should handle this scenario by checking the response for each document.
   *   <li>Each document in the batch must have a unique name.
   *   <li>It is not possible to assign a custom document ID to the documents in the batch. The
   *       document ID will be generated by the broker.
   *   <li>The total size of the batch must not exceed the multipart request size limit of the
   *       gateway.
   *   <li>The documents can only be created in a single store. If you need to create documents in
   *       multiple stores, you must create separate batches for each store.
   * </ul>
   *
   * <br>
   *
   * <pre>
   *   zeebeClient
   *   .newCreateDocumentBatchCommand()
   *   .addDocument()
   *   .content(inputStream1)
   *   .fileName("file1.txt")
   *   .timeToLive(Duration.ofDays(1))
   *   .done()
   *   .addDocument()
   *   .content(inputStream2)
   *   .fileName("file2.txt")
   *   .timeToLive(Duration.ofDays(1))
   *   .done()
   *   </pre>
   *
   * @return a builder for the command
   */
  CreateDocumentBatchCommandStep1 newCreateDocumentBatchCommand();

  /**
   * Command to get a document.
   *
   * <pre>
   *   camundaClient
   *   .newDocumentContentGetRequest(documentId)
   *   .storeId(storeId)
   *   .send();
   *   </pre>
   *
   * @param documentId the id of the document
   * @return a builder for the request
   */
  DocumentContentGetRequest newDocumentContentGetRequest(String documentId);

  /**
   * Command to get a document.
   *
   * <pre>
   *   camundaClient
   *   .newDocumentContentGetRequest(documentReferenceResponse)
   *   .send();
   *   </pre>
   *
   * @param documentReferenceResponse the reference of the document
   * @return a builder for the request
   */
  DocumentContentGetRequest newDocumentContentGetRequest(
      DocumentReferenceResponse documentReferenceResponse);

  /**
   * Command to create a document link.
   *
   * <pre>
   *   camundaClient
   *   .newCreateDocumentLinkCommand(documentId)
   *   .storeId(storeId)
   *   .timeToLive(Duration.ofHours(1))
   *   .send();
   *   </pre>
   *
   * @param documentId the id of the document
   * @return a builder for the command
   */
  CreateDocumentLinkCommandStep1 newCreateDocumentLinkCommand(String documentId);

  /**
   * Command to create a document link.
   *
   * <pre>
   *   camundaClient
   *   .newCreateDocumentLinkCommand(documentReferenceResponse)
   *   .timeToLive(Duration.ofHours(1))
   *   .send();
   *   </pre>
   *
   * @param documentReferenceResponse the reference of the document
   * @return a builder for the command
   */
  CreateDocumentLinkCommandStep1 newCreateDocumentLinkCommand(
      DocumentReferenceResponse documentReferenceResponse);

  /**
   * Command to delete a document.
   *
   * <pre>
   *   camundaClient
   *   .newDeleteDocumentCommand(documentId)
   *   .storeId(storeId)
   *   .send();
   *   </pre>
   *
   * @param documentId the id of the document
   * @return a builder for the command
   */
  DeleteDocumentCommandStep1 newDeleteDocumentCommand(String documentId);

  /**
   * Command to delete a document.
   *
   * <pre>
   *   camundaClient
   *   .newDeleteDocumentCommand(documentReferenceResponse)
   *   .send();
   *   </pre>
   *
   * @param documentReferenceResponse the reference of the document
   * @return a builder for the command
   */
  DeleteDocumentCommandStep1 newDeleteDocumentCommand(
      DocumentReferenceResponse documentReferenceResponse);

  /**
   * Command to create a tenant.
   *
   * <pre>
   * camundaClient
   *  .newCreateTenantCommand()
   *  .tenantId("tenant-id")
   *  .name("Tenant Name")
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  CreateTenantCommandStep1 newCreateTenantCommand();

  /**
   * Creates a command to update the name of an existing tenant.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUpdateTenantCommand("my-tenant-id") // Specify the tenant id
   *   .name("Updated Tenant Name")   // Set the new tenant name
   *   .send();                       // Send the command to the broker
   * </pre>
   *
   * @param tenantId the unique identifier of the tenant to be updated
   * @return a builder to configure and send the update tenant command
   */
  UpdateTenantCommandStep1 newUpdateTenantCommand(String tenantId);

  /**
   * Request to get a tenant by tenant ID.
   *
   * <pre>
   *
   * camundaClient
   *  .newTenantGetRequest("tenantId")
   *  .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant
   * @return a builder for the request to get a tenant by ID
   */
  TenantGetRequest newTenantGetRequest(String tenantId);

  /**
   * Executes a search request to query tenants.
   *
   * <pre>
   *
   * camundaClient
   *  .newTenantsSearchRequest()
   *  .filter((f) -> f.name("tenantName"))
   *  .sort((s) -> s.name().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the tenants search request
   */
  TenantsSearchRequest newTenantsSearchRequest();

  /**
   * Command to delete a tenant.
   *
   * <pre>
   * camundaClient
   *  .newDeleteTenantCommand(tenantId)
   *  .send();
   * </pre>
   *
   * @param tenantId the id of the tenant to delete
   * @return a builder for the delete tenant command
   */
  DeleteTenantCommandStep1 newDeleteTenantCommand(String tenantId);

  /**
   * Command to assign a mapping rule to a tenant.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newAssignMappingRuleToTenantCommand()
   *   .mappingRuleId("mappingRuleId")
   *   .tenantId("tenantId")
   *   .send();
   * </pre>
   *
   * <p>This command sends an HTTP PUT request to assign the specified mapping rule to the given
   * tenant.
   *
   * @return a builder for the assign mapping rule to tenant command
   */
  AssignMappingRuleToTenantCommandStep1 newAssignMappingRuleToTenantCommand();

  /**
   * Command to assign a user to a tenant.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newAssignUserToTenantCommand()
   *   .username(username)
   *   .tenantId(tenantId)
   *   .send();
   * </pre>
   *
   * <p>This command sends an HTTP PUT request to assign the specified user to the given tenant.
   *
   * @return a builder for the assign user to tenant command
   */
  AssignUserToTenantCommandStep1 newAssignUserToTenantCommand();

  /**
   * Command to unassign a user from a tenant.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUnassignUserFromTenantCommand()
   *   .username(username)
   *   .tenantId(tenantId)
   *   .send();
   * </pre>
   *
   * <p>This command sends an HTTP DELETE request to unassign the specified user from the given
   * tenant.
   *
   * @return a builder for the unassign user from tenant command
   */
  UnassignUserFromTenantCommandStep1 newUnassignUserFromTenantCommand();

  /**
   * Command to assign a group to a tenant.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newAssignGroupToTenantCommand()
   *   .groupId("groupId")
   *   .tenantId("tenantId")
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the assign group to tenant command
   */
  AssignGroupToTenantCommandStep1 newAssignGroupToTenantCommand();

  /**
   * Command to unassign a group from a tenant.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUnassignGroupFromTenantCommand()
   *   .groupId("groupId")
   *   .tenantId("tenantId")
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the unassign group from tenant command
   */
  UnassignGroupFromTenantCommandStep1 newUnassignGroupFromTenantCommand();

  /**
   * Command to assign a client to a group.
   *
   * <pre>
   *
   * camundaClient
   *  .newAssignClientToGroupCommand()
   *  .clientId("clientId")
   *  .groupId("groupId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the assign client to group command
   */
  AssignClientToGroupCommandStep1 newAssignClientToGroupCommand();

  /**
   * Command to unassign a client from a group.
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUnassignClientFromGroupCommand()
   *   .clientId("clientId")
   *   .groupId("groupId")
   *   .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the unassign client from group command
   */
  UnassignClientFromGroupCommandStep1 newUnassignClientFromGroupCommand();

  /**
   * Command to assign a client to a tenant.
   *
   * <pre>
   *
   * camundaClient
   *  .newAssignClientToTenantCommand()
   *  .clientId("clientId")
   *  .tenantId("tenantId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the assign client to tenant command
   */
  AssignClientToTenantCommandStep1 newAssignClientToTenantCommand();

  /**
   * Command to unassign a client from a tenant.
   *
   * <pre>
   *
   * camundaClient
   *  .newUnassignClientFromTenantCommand()
   *  .clientId("clientId")
   *  .tenantId("tenantId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the unassign client from tenant command
   */
  UnassignClientFromTenantCommandStep1 newUnassignClientFromTenantCommand();

  /**
   * Command to unassign a mapping rule from a tenant.
   *
   * <pre>
   *
   * camundaClient
   *  .newUnassignMappingRuleFromTenantCommand()
   *  .mappingRuleId("mappingRuleId")
   *  .tenantId("tenantId")
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder to configure and send the unassign mapping rule from tenant command
   */
  UnassignMappingRuleFromTenantCommandStep1 newUnassignMappingRuleFromTenantCommand();

  /**
   * Command to create an authorization
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newCreateAuthorizationCommand()
   *   .ownerId(ownerId)
   *   .ownerType(ownerType)
   *   .resourceId(resourceId) // or .resourcePropertyName(resourcePropertyName)
   *   .resourceType(resourceType)
   *   .permission(PermissionType.READ)
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the create authorization command
   */
  CreateAuthorizationCommandStep1 newCreateAuthorizationCommand();

  /**
   * Request to get an authorization by authorization key.
   *
   * <pre>
   *
   * camundaClient
   *  .newAuthorizationGetRequest(authorizationKey)
   *  .send();
   * </pre>
   *
   * @param authorizationKey the authorizationKey of the authorization
   * @return a builder for the request to get an authorization
   */
  AuthorizationGetRequest newAuthorizationGetRequest(long authorizationKey);

  /**
   * Executes a search request to query authorizations.
   *
   * <pre>
   *
   * camundaClient
   *  .newAuthorizationSearchRequest()
   *  .filter((f) -> f.ownerType("ownerType"))
   *  .sort((s) -> s.ownerId().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the authorizations search request
   */
  AuthorizationsSearchRequest newAuthorizationSearchRequest();

  /**
   * Search the current authenticated principal's own authorization records. Unlike {@link
   * #newAuthorizationSearchRequest()}, this endpoint requires no {@code AUTHORIZATION:READ}
   * permission — it returns only authorizations that apply to the caller (directly or via group,
   * role, or mapping rule membership).
   *
   * <p>Example usage:
   *
   * <pre>
   *
   * camundaClient
   *  .newOwnAuthorizationSearchRequest()
   *  .filter((f) -> f.resourceType("PROCESS_DEFINITION"))
   *  .send();
   * </pre>
   *
   * @return a builder for the own authorizations search request
   */
  AuthorizationsSearchRequest newOwnAuthorizationSearchRequest();

  /**
   * Command to delete an authorization
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newDeleteAuthorizationCommand(authorizationKey)
   *   .send();
   * </pre>
   *
   * @param authorizationKey the key of the authorization to delete
   * @return a builder to configure and send the delete authorization command
   */
  DeleteAuthorizationCommandStep1 newDeleteAuthorizationCommand(long authorizationKey);

  /**
   * Command to update an authorization
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newUpdateAuthorizationCommand(authorizationKey)
   *   .ownerId(ownerId)
   *   .ownerType(ownerType)
   *   .resourceId(resourceId) // or .resourcePropertyName(resourcePropertyName)
   *   .resourceType(resourceType)
   *   .permissionTypes(Set.of(PermissionType.READ))
   *   .send();
   * </pre>
   *
   * @param authorizationKey the key of the authorization to update
   * @return a builder to configure and send the update authorization command
   */
  UpdateAuthorizationCommandStep1 newUpdateAuthorizationCommand(long authorizationKey);

  /**
   * Command to create a batch operation
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newCreateBatchOperationCommand()
   *   .processInstanceCancel()
   *   .filter(filter)
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the create batch operation command
   */
  CreateBatchOperationCommandStep1 newCreateBatchOperationCommand();

  /**
   * Request to get a single batch operation by batch operation key.
   *
   * <pre>
   * camundaClient
   *  .newBatchOperationGetRequest(batchOperationKey)
   *  .send();
   * </pre>
   *
   * @param batchOperationKey the key which identifies the corresponding batch operation
   * @return a builder for the request
   */
  BatchOperationGetRequest newBatchOperationGetRequest(String batchOperationKey);

  /**
   * Executes a search request to query batch operations.
   *
   * <pre>
   *
   * camundaClient
   *  .newBatchOperationSearchRequest()
   *  .filter((f) -> f.state(state))
   *  .sort((s) -> s.startDate().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the groups search request
   */
  BatchOperationSearchRequest newBatchOperationSearchRequest();

  /**
   * Command to cancel a batch operation
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newCancelBatchOperationCommand("123")
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the cancel batch operation command
   */
  CancelBatchOperationStep1 newCancelBatchOperationCommand(String batchOperationKey);

  /**
   * Command to suspend a batch operation
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newSuspendBatchOperationCommand("123L")
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the suspend batch operation command
   */
  SuspendBatchOperationStep1 newSuspendBatchOperationCommand(String batchOperationKey);

  /**
   * Command to resume a batch operation
   *
   * <p>Example usage:
   *
   * <pre>
   * camundaClient
   *   .newResumeBatchOperationCommand("123L")
   *   .send();
   * </pre>
   *
   * @return a builder to configure and send the resume batch operation command
   */
  ResumeBatchOperationStep1 newResumeBatchOperationCommand(String batchOperationKey);

  /**
   * Executes a search request to query batch operation items.
   *
   * <pre>
   *
   * camundaClient
   *  .newBatchOperationItemSearchRequest()
   *  .filter((f) -> f.state(state))
   *  .sort((s) -> s.itemKey().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the groups search request
   */
  BatchOperationItemSearchRequest newBatchOperationItemsSearchRequest();

  /**
   * Command to assign a mapping rule to a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newAssignMappingRuleToGroupCommand()
   *  .mappingRuleId(mappingRuleId)
   *  .groupId(groupId)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  AssignMappingRuleToGroupStep1 newAssignMappingRuleToGroupCommand();

  /**
   * Command to unassign a mapping rule from a group.
   *
   * <pre>
   *
   *
   * camundaClient
   *  .newUnassignMappingRuleFromGroupCommand()
   *  .mappingRuleId(mappingRuleId)
   *  .groupId(groupId)
   *  .send();
   * </pre>
   *
   * <p>This command is only sent via REST over HTTP, not via gRPC <br>
   *
   * @return a builder for the command
   */
  UnassignMappingRuleFromGroupStep1 newUnassignMappingRuleFromGroupCommand();

  /**
   * Request to get a group by group ID.
   *
   * <pre>
   *
   * camundaClient
   *  .newGroupGetRequest(groupId)
   *  .send();
   * </pre>
   *
   * @param groupId the ID of the group
   * @return a builder for the request to get a group
   */
  GroupGetRequest newGroupGetRequest(String groupId);

  /**
   * Executes a search request to query groups.
   *
   * <pre>
   *
   * camundaClient
   *  .newGroupsSearchRequest()
   *  .filter((f) -> f.name(name))
   *  .sort((s) -> s.name().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the groups search request
   */
  GroupsSearchRequest newGroupsSearchRequest();

  /**
   * Executes a search request to query users by group.
   *
   * <pre>
   *
   * camundaClient
   *  .newUsersByGroupSearchRequest(groupId)
   *  .sort((s) -> s.username().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the users by group search request
   */
  UsersByGroupSearchRequest newUsersByGroupSearchRequest(String groupId);

  /**
   * Retrieves the call hierarchy for a given process instance by its key.
   *
   * <pre>
   * camundaClient
   *   .newProcessInstanceGetCallHierarchyRequest(processInstanceKey)
   *   .send();
   * </pre>
   *
   * <p>The returned hierarchical structure represents the relationship of the given process
   * instance to its parent and child process instances, if any.
   *
   * @param processInstanceKey the key of the process instance
   * @return a builder for the request
   */
  ProcessInstanceGetCallHierarchyRequest newProcessInstanceGetCallHierarchyRequest(
      Long processInstanceKey);

  /**
   * Executes a search request to query mapping rules by group.
   *
   * <pre>
   *   camundaClient
   *    .newMappingRulesByGroupSearchRequest(groupId)
   *    .filter((f) -> f.mappingRuleId(mappingRuleId))
   *    .sort((s) -> s.mappingRuleId().asc())
   *    .page((p) -> p.limit(100))
   *    .send();
   * </pre>
   *
   * @param groupId the ID of the group
   * @return a builder for the mapping rules by group search request
   */
  MappingRulesByGroupSearchRequest newMappingRulesByGroupSearchRequest(String groupId);

  /**
   * Executes a search request to query mapping rules by role.
   *
   * <pre>
   * camundaClient
   *  .newMappingRulesByRoleSearchRequest("roleId")
   *  .filter((f) -> f.mappingRuleId("mapping-rule-123"))
   *  .sort((s) -> s.mappingRuleId().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @param roleId the ID of the role
   * @return a builder for the mapping rules by role search request
   */
  MappingRulesByRoleSearchRequest newMappingRulesByRoleSearchRequest(String roleId);

  /**
   * Executes a search request to query mapping rules by tenant.
   *
   * <pre>
   * camundaClient
   *  .newMappingRulesByTenantSearchRequest("tenantId")
   *  .filter((f) -> f.mappingRuleId("mapping-rule-123"))
   *  .sort((s) -> s.mappingRuleId().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant
   * @return a builder for the mapping rules by tenant search request
   */
  MappingRulesByTenantSearchRequest newMappingRulesByTenantSearchRequest(String tenantId);

  /**
   * Executes a search request to query mapping rules.
   *
   * <pre>
   * camundaClient
   *  .newMappingRulesSearchRequest()
   *  .filter((f) -> f.mappingRuleId("mapping-rule-123"))
   *  .sort((s) -> s.mappingRuleId().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the mapping rules search request
   */
  MappingRulesSearchRequest newMappingRulesSearchRequest();

  /**
   * Executes a search request to query roles by group.
   *
   * <pre>
   *   camundaClient
   *    .newRolesByGroupSearchRequest(groupId)
   *    .filter((f) -> f.roleName(roleName))
   *    .sort((s) -> s.roleName().asc())
   *    .page((p) -> p.limit(100))
   *    .send();
   *  </pre>
   *
   * @param groupId the ID of the group
   * @return a builder for the roles by group search request
   */
  RolesByGroupSearchRequest newRolesByGroupSearchRequest(String groupId);

  /**
   * Executes a search request to query incidents by process instance key.
   *
   * <pre>
   *   camundaClient
   *    .newIncidentSearchByProcessInstanceKey(processInstanceKey)
   *    .sort((s) -> s.incidentKey().desc())
   *    .page((p) -> p.limit(100))
   *    .send();
   * </pre>
   */
  IncidentsByProcessInstanceSearchRequest newIncidentsByProcessInstanceSearchRequest(
      long processInstanceKey);

  /**
   * Executes a search request to query groups by role.
   *
   * <pre>
   * camundaClient
   *  .newGroupsByRoleSearchRequest("roleId")
   *  .sort((s) -> s.groupdId().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @param roleId the ID of the role
   * @return a builder for the groups by role search request
   */
  GroupsByRoleSearchRequest newGroupsByRoleSearchRequest(String roleId);

  /**
   * Executes a search request to query groups by tenant.
   *
   * <pre>
   * camundaClient
   *  .newGroupsByTenantSearchRequest("tenantId")
   *  .sort((s) -> s.groupId().desc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @param tenantId the ID of the tenant
   * @return a builder for the groups by tenant search request
   */
  GroupsByTenantSearchRequest newGroupsByTenantSearchRequest(String tenantId);

  /**
   * Executes a search request to query jobs.
   *
   * <pre>
   * camundaClient
   *  .newJobSearchRequest()
   *  .filter((f) -> f.jobKey(userTaskKey))
   *  .sort((s) -> s.endTime.asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the job search request
   */
  JobSearchRequest newJobSearchRequest();

  /**
   * Executes a search request to query message subscriptions.
   *
   * <pre>
   * camundaClient
   *  .newMessageSubscriptionSearchRequest()
   *  .filter((f) -> f.messageSubscriptionKey(messageSubscriptionKey))
   *  .sort((s) -> s.messageName().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the message subscription search request
   */
  MessageSubscriptionSearchRequest newMessageSubscriptionSearchRequest();

  /**
   * Executes a search request to query correlated message subscriptions.
   *
   * <pre>
   * camundaClient
   *  .newCorrelatedMessageSubscriptionSearchRequest()
   *  .filter((f) -> f.messageName("myMessage"))
   *  .sort((s) -> s.correlationTime().desc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the correlated message subscription search request
   */
  CorrelatedMessageSubscriptionSearchRequest newCorrelatedMessageSubscriptionSearchRequest();

  /**
   * Executes a search request to query incidents by element instance key.
   *
   * <pre>
   *   camundaClient
   *    .newIncidentsByElementInstanceSearchRequest(elementInstanceKey)
   *    .sort((s) -> s.incidentKey().desc())
   *    .page((p) -> p.limit(100))
   *    .send();
   * </pre>
   *
   * @param elementInstanceKey the key of the element instance
   * @return a builder for the incidents by element instance search request
   */
  IncidentsByElementInstanceSearchRequest newIncidentsByElementInstanceSearchRequest(
      long elementInstanceKey);

  /**
   * Executes a search request to query the effective variables of an element instance: the
   * variables visible from its scope. Returns deduplicated variables where the innermost scope wins
   * when the same variable name exists at multiple scope levels (the element instance, its
   * enclosing sub-processes and the process instance).
   *
   * <pre>
   *   long elementInstanceKey = ...;
   *
   *  camundaClient
   *   .newElementInstanceEffectiveVariableSearchRequest(elementInstanceKey)
   *   .filter((f) -> f.name("city"))
   *   .sort((s) -> s.name().asc())
   *   .page((p) -> p.limit(100))
   *   .withFullValues()
   *   .send();
   * </pre>
   *
   * @param elementInstanceKey the key of the element instance
   * @return a builder for the element instance effective variable search request
   */
  ElementInstanceEffectiveVariableSearchRequest newElementInstanceEffectiveVariableSearchRequest(
      long elementInstanceKey);

  /**
   * Request to get an audit log by audit log key.
   *
   * <pre>
   *   camundaClient
   *    .newAuditLogGetRequest(auditLogKey)
   *    .send();
   * </pre>
   *
   * @param auditLogKey the key that identifies the corresponding audit log
   * @return a builder for the audit log request
   */
  AuditLogGetRequest newAuditLogGetRequest(String auditLogKey);

  /**
   * Executes a search request to query audit logs by the audit log key.
   *
   * <pre>
   *   camundaClient
   *    .newAuditLogSearchRequest()
   *    .filter((f) -> f.processInstanceKey("myProcessInstanceKey"))
   *    .sort((s) -> s.processDefinitionId().desc())
   *    .page((p) -> p.limit(100))
   *    .send();
   * </pre>
   *
   * @return a builder for the incidents by element instance search request
   */
  AuditLogSearchRequest newAuditLogSearchRequest();

  /**
   * Executes a search request to query element instance wait states.
   *
   * <pre>
   *   camundaClient
   *    .newElementInstanceWaitStateSearchRequest()
   *    .filter((f) -> f.processInstanceKey(myProcessInstanceKey))
   *    .page((p) -> p.limit(100))
   *    .send();
   * </pre>
   *
   * @return a builder for the element instance wait state search request
   */
  ElementInstanceWaitStateSearchRequest newElementInstanceWaitStateSearchRequest();

  /**
   * Executes a search request to query audit logs related to a user task.
   *
   * <pre>
   *   long userTaskKey = ...;
   *
   *  camundaClient
   *   .newUserTaskAuditLogSearchRequest(userTaskKey)
   *   .filter((f) -> f.actorId("actorId"))
   *   .sort((s) -> s.timestamp().desc())
   *   .page((p) -> p.limit(100))
   *   .send();
   * </pre>
   *
   * @param userTaskKey the key of the user task
   * @return a builder for the user task audit log search request
   */
  UserTaskAuditLogSearchRequest newUserTaskAuditLogSearchRequest(long userTaskKey);

  /**
   * Get statistics about process instances, grouped by process definition and tenant.
   *
   * <pre>
   *
   *  camundaClient
   *  .newProcessDefinitionInstanceStatisticsRequest()
   *  .sort((s) -> s.processDefinitionId().asc())
   *  .page((p) -> p.limit(100))
   *  .send();
   * </pre>
   *
   * @return a builder for the process definition instance statistics request
   */
  ProcessDefinitionInstanceStatisticsRequest newProcessDefinitionInstanceStatisticsRequest();

  /**
   * Get statistics about process instances, grouped by version for a given process definition.
   *
   * <pre>
   *    camundaClient
   *    .newProcessDefinitionInstanceVersionStatisticsRequest(processDefinitionId)
   *    .filter((f) -> f.tenantId("tenantId"))
   *    .sort((s) -> s.processDefinitionVersion().asc())
   *    .page((p) -> p.limit(100))
   *    .send();
   *  </pre>
   *
   * @param processDefinitionId the id of the process definition
   * @return a builder for the process definition version instance statistics request
   */
  ProcessDefinitionInstanceVersionStatisticsRequest
      newProcessDefinitionInstanceVersionStatisticsRequest(String processDefinitionId);

  /**
   * Command to evaluate root-level conditional start events for process definitions.
   *
   * <pre>
   * camundaClient
   *  .newEvaluateConditionalCommand()
   *  .variables(json)
   *  .send();
   *
   * // Or for a specific process definition and tenant:
   * camundaClient
   *  .newEvaluateConditionalCommand()
   *  .variables(json)
   *  .processDefinitionKey(12345L)
   *  .tenantId("tenant-1")
   *  .send();
   * </pre>
   *
   * @return a builder for the request to evaluate root-level conditional start events
   */
  EvaluateConditionalCommandStep1 newEvaluateConditionalCommand();

  /**
   * Retrieves statistics about active process instances that currently have active incidents,
   * grouped by incident error hash code.
   *
   * <pre>
   * camundaClient
   *  .newIncidentProcessInstanceStatisticsByErrorRequest()
   *  .page(p -> p.limit(50))
   *  .sort(s -> s.activeInstancesWithErrorCount().desc())
   *  .send();
   * </pre>
   *
   * @return a builder for querying process instance statistics grouped by incident error
   */
  IncidentProcessInstanceStatisticsByErrorRequest
      newIncidentProcessInstanceStatisticsByErrorRequest();

  /**
   * Command to send a probe and wait for the answer of the worker that collected it (alpha).
   *
   * <pre>
   * camundaClient
   *  .newCreateProbeCommand()
   *  .probeId("validate-configuration/io.camunda:aws-credential:1")
   *  .input("={region: \"eu-west-1\", accessKey: camunda.secrets.awsKey}")
   *  .requestTimeout(Duration.ofSeconds(10))
   *  .send();
   * </pre>
   *
   * <p>A probe that no worker collected before its deadline fails with a {@code ProblemException}
   * with status 404 ({@code NO_WORKER}), as every error of the cluster does.
   *
   * <p>The command is marked as <strong>experimental</strong> and may undergo changes or
   * improvements in future releases.
   *
   * @return a builder for the command
   */
  @ExperimentalApi("https://github.com/camunda/camunda/issues/71322")
  CreateProbeCommandStep1 newCreateProbeCommand();

  /**
   * Command to evaluate an expression.
   *
   * <pre>
   * camundaClient
   *  .newEvaluateExpressionCommand()
   *  .expression("=x + y")
   *  .tenantId("tenant_123")
   *  .send();
   * </pre>
   *
   * @return a builder for the command
   */
  EvaluateExpressionCommandStep1 newEvaluateExpressionCommand();

  /**
   * Executes a statistics request that returns counts of active process instances with active
   * incidents, grouped by process definition.
   *
   * <p>The statistics are scoped to a specific incident error and therefore require an error hash
   * code to be provided.
   *
   * <p>Each result item represents a single process definition (including version and tenant) and
   * contains the number of active process instances that currently have an incident with the given
   * error hash code.
   *
   * <pre>
   * camundaClient
   *  .newIncidentProcessInstanceStatisticsByDefinitionRequest(errorHashCode)
   *  .page(p -> p.limit(50))
   *  .sort(s -> s.activeInstancesWithErrorCount().desc())
   *  .send();
   * </pre>
   *
   * @param errorHashCode the error hash code to filter the incidents by
   * @return a builder for the incident process instance statistics request grouped by definition
   */
  IncidentProcessInstanceStatisticsByDefinitionRequest
      newIncidentProcessInstanceStatisticsByDefinitionRequest(int errorHashCode);

  /**
   * Retrieves a resource by key.
   *
   * <pre>
   * long resourceKey = ...;
   *
   * camundaClient
   *  .newResourceGetRequest(resourceKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the request to get a resource
   */
  ResourceGetRequest newResourceGetRequest(long resourceKey);

  /**
   * Retrieves a resource content by key.
   *
   * <pre>
   * long resourceKey = ...;
   *
   * camundaClient
   *  .newResourceContentGetRequest(resourceKey)
   *  .send();
   * </pre>
   *
   * @deprecated since 8.10, use {@link #newResourceContentBinaryGetRequest(long)} instead.
   * @return a builder for the request to get an RPA resource content as JSON
   */
  @Deprecated
  ResourceContentGetRequest newResourceContentGetRequest(long resourceKey);

  /**
   * Retrieves a resource content as binary by key.
   *
   * <pre>
   * long resourceKey = ...;
   *
   * camundaClient
   *  .newResourceContentBinaryGetRequest(resourceKey)
   *  .send();
   * </pre>
   *
   * @return a builder for the request to get a resource content as binary
   */
  ResourceContentGetRequest newResourceContentBinaryGetRequest(long resourceKey);

  /**
   * Creates a command to create a new agent instance.
   *
   * <pre>
   *   CreateAgentInstanceResponse response = camundaClient
   *       .newCreateAgentInstanceCommand()
   *       .elementInstanceKey(2251799813685248L)
   *       .jobKey(jobKey)
   *       .jobLeaseToken(jobLeaseToken)
   *       .history(List.of(configurationHistoryItem))
   *       .send()
   *       .join();
   * </pre>
   *
   * @return a builder for creating an agent instance
   */
  CreateAgentInstanceCommandStep1 newCreateAgentInstanceCommand();

  /**
   * Creates a command to update an existing agent instance.
   *
   * <pre>
   *   camundaClient
   *       .newUpdateAgentInstanceCommand(agentInstanceKey)
   *       .elementInstanceKey(elementInstanceKey)
   *       .status(AgentInstanceUpdateStatus.THINKING)
   *       .jobKey(jobKey)
   *       .jobLeaseToken(jobLeaseToken)
   *       .send()
   *       .join();
   * </pre>
   *
   * @param agentInstanceKey the key of the agent instance to update
   * @return a builder for updating the agent instance
   */
  UpdateAgentInstanceCommandStep1 newUpdateAgentInstanceCommand(long agentInstanceKey);

  /**
   * Creates a request to create a new global task listener.
   *
   * <pre>
   *   GlobalTaskListenerResponse response = camundaClient
   *       .newCreateGlobalTaskListenerRequest()
   *       .id("my-listener")
   *       .type("my-job-type")
   *       .eventTypes(GlobalTaskListenerEventType.ALL)
   *       .send()
   *       .join();
   * </pre>
   *
   * @return a builder for creating a global task listener
   */
  CreateGlobalTaskListenerCommandStep1 newCreateGlobalTaskListenerRequest();

  /**
   * Creates a request to update an existing global task listener.
   *
   * <pre>
   *   GlobalTaskListenerResponse response = camundaClient
   *       .newUpdateGlobalTaskListenerRequest("my-listener")
   *       .type("my-job-type")
   *       .eventTypes(GlobalTaskListenerEventType.ALL)
   *       .send()
   *       .join();
   * </pre>
   *
   * @param id the id of the global listener to update
   * @return a builder for updating a global task listener
   */
  UpdateGlobalTaskListenerCommandStep1 newUpdateGlobalTaskListenerRequest(final String id);

  /**
   * Creates a request to delete a global task listener.
   *
   * <pre>
   *   camundaClient
   *       .newDeleteGlobalTaskListenerRequest("my-listener")
   *       .send();
   * </pre>
   *
   * @param id the id of the global listener to delete
   * @return a builder for deleting a global task listener
   */
  DeleteGlobalTaskListenerCommandStep1 newDeleteGlobalTaskListenerRequest(final String id);

  /**
   * Creates a request to fetch a global task listener by id.
   *
   * <pre>
   *   camundaClient
   *       .newGlobalTaskListenerGetRequest("my-listener")
   *       .send();
   * </pre>
   *
   * @return a builder for fetching a global task listener
   */
  GlobalTaskListenerGetRequest newGlobalTaskListenerGetRequest(final String id);

  /**
   * Creates a request to search for global task listeners.
   *
   * <p>Global task listeners can be searched with filtering and sorting capabilities:
   *
   * <pre>
   *   camundaClient
   *       .newGlobalTaskListenerSearchRequest()
   *       .filter(f -> f.source(GlobalListenerSource.CONFIGURATION))
   *       .sort(s -> s.priority().desc())
   *       .send();
   * </pre>
   *
   * @return a builder for searching global task listeners
   */
  GlobalTaskListenerSearchRequest newGlobalTaskListenerSearchRequest();

  /**
   * Creates a request to fetch an agent definition by its key.
   *
   * <pre>
   *   camundaClient
   *       .newAgentDefinitionGetRequest(agentDefinitionKey)
   *       .send();
   * </pre>
   *
   * @param agentDefinitionKey the key of the agent definition to retrieve
   * @return a builder for fetching an agent definition
   */
  AgentDefinitionGetRequest newAgentDefinitionGetRequest(long agentDefinitionKey);

  /**
   * Creates a request to search for agent definitions.
   *
   * <p>Agent definitions can be searched with filtering and sorting capabilities:
   *
   * <pre>
   *   camundaClient
   *       .newAgentDefinitionSearchRequest()
   *       .filter(f -> f.agentType(AgentDefinitionType.AI_AGENT_SUB_PROCESS))
   *       .sort(s -> s.processDefinitionKey().desc())
   *       .send();
   * </pre>
   *
   * @return a builder for searching agent definitions
   */
  AgentDefinitionSearchRequest newAgentDefinitionSearchRequest();

  /**
   * Creates a request to fetch an agent instance by its key.
   *
   * <pre>
   *   camundaClient
   *       .newAgentInstanceGetRequest(agentInstanceKey)
   *       .send();
   * </pre>
   *
   * @param agentInstanceKey the key of the agent instance to retrieve
   * @return a builder for fetching an agent instance
   */
  AgentInstanceGetRequest newAgentInstanceGetRequest(long agentInstanceKey);

  /**
   * Creates a request to search for agent instances.
   *
   * <p>Agent instances can be searched with filtering and sorting capabilities:
   *
   * <pre>
   *   camundaClient
   *       .newAgentInstanceSearchRequest()
   *       .filter(f -> f.status(AgentInstanceStatus.COMPLETED))
   *       .sort(s -> s.creationDate().desc())
   *       .send();
   * </pre>
   *
   * @return a builder for searching agent instances
   */
  AgentInstanceSearchRequest newAgentInstanceSearchRequest();

  /**
   * Creates a request to search for cases.
   *
   * <p>Cases can be searched with filtering and sorting capabilities. Each case is returned with
   * its stages:
   *
   * <pre>
   *   camundaClient
   *       .newCaseSearchRequest()
   *       .filter(f -> f.businessId("order-123").state(CaseState.ACTIVE))
   *       .sort(s -> s.title().asc())
   *       .send();
   * </pre>
   *
   * @return a builder for searching cases
   */
  CaseSearchRequest newCaseSearchRequest();

  /**
   * Retrieves one case with its stages and stage graph.
   *
   * @param caseKey the key of the case to retrieve
   * @return a request for the case
   */
  CaseGetRequest newCaseGetRequest(long caseKey);

  /**
   * Creates a request to search the conversation history of an agent instance.
   *
   * <pre>
   *   camundaClient
   *       .newAgentInstanceHistorySearchRequest(agentInstanceKey)
   *       .filter(f -> f.role(AgentInstanceHistoryRole.USER))
   *       .sort(s -> s.producedAt().asc())
   *       .send();
   * </pre>
   *
   * @param agentInstanceKey the key of the agent instance whose history to search
   * @return a builder for searching agent instance history
   */
  AgentInstanceHistorySearchRequest newAgentInstanceHistorySearchRequest(long agentInstanceKey);

  /**
   * Command to resolve a batch of secret references in a single round-trip.
   *
   * <p>Each reference is authorized and resolved independently, so a reference that cannot be
   * resolved never fails the others. Such a failure is returned as data on the response, not as an
   * exception: the resolved references are available on {@link
   * io.camunda.client.api.response.ResolveSecretsResponse#getResolved()} and the failed ones on
   * {@link io.camunda.client.api.response.ResolveSecretsResponse#getErrors()}. Only a rejected
   * request, for example one exceeding the maximum batch size, completes the command exceptionally.
   *
   * <pre>
   *   camundaClient
   *       .newResolveSecretsCommand()
   *       .references(List.of("camunda.secrets.token"))
   *       .send();
   * </pre>
   *
   * @return a builder for the command
   */
  ResolveSecretsCommandStep1 newResolveSecretsCommand();

  /**
   * Command to list the secret reference names the caller is authorized to see. It never returns
   * secret values, only the reference names.
   *
   * <pre>
   *   camundaClient
   *       .newListSecretsCommand()
   *       .filter(f -&gt; f.status(SecretStatus.EXPIRED))
   *       .send();
   * </pre>
   *
   * @return a builder for the command
   */
  ListSecretsCommandStep1 newListSecretsCommand();
}
