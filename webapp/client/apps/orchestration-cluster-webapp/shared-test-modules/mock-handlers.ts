/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {http, HttpResponse} from 'msw';
import {
	endpoints,
	queryProcessDefinitionsRequestBodySchema,
	queryElementInstanceInspectionRequestBodySchema,
	type QueryProcessDefinitionsRequestBody,
	type QueryElementInstanceInspectionRequestBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {createEndpointMock} from './mock-endpoint';
import {SAAS_AUDIENCE} from './api-mocks/saas';

const mockQueryUserTasksEndpoint = createEndpointMock({
	endpoint: endpoints.queryUserTasks.getUrl(),
	method: endpoints.queryUserTasks.method,
});

const mockGetProcessDefinitionInstanceStatisticsEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessDefinitionInstanceStatistics.getUrl(),
	method: endpoints.getProcessDefinitionInstanceStatistics.method,
});

const mockQueryProcessDefinitionsEndpoint = createEndpointMock({
	endpoint: endpoints.queryProcessDefinitions.getUrl(),
	method: endpoints.queryProcessDefinitions.method,
});

const mockQueryProcessDefinitionsByFilterEndpoint = ({
	getResponse,
}: {
	getResponse: (filter: QueryProcessDefinitionsRequestBody['filter']) => Response;
}) =>
	http.post(endpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
		const {filter} = queryProcessDefinitionsRequestBodySchema.parse(await request.json());
		return getResponse(filter);
	});

const mockQueryMessageSubscriptionsEndpoint = createEndpointMock({
	endpoint: endpoints.queryMessageSubscriptions.getUrl(),
	method: endpoints.queryMessageSubscriptions.method,
});

const mockQueryJobsEndpoint = createEndpointMock({
	endpoint: endpoints.queryJobs.getUrl(),
	method: endpoints.queryJobs.method,
});

const mockQueryElementInstanceInspectionEndpoint = createEndpointMock({
	endpoint: endpoints.queryElementInstanceInspection.getUrl(),
	method: endpoints.queryElementInstanceInspection.method,
});

const mockQueryElementInstanceInspectionByFilterEndpoint = ({
	getResponse,
}: {
	getResponse: (filter: QueryElementInstanceInspectionRequestBody['filter']) => Response;
}) =>
	http.post(endpoints.queryElementInstanceInspection.getUrl(), async ({request}) => {
		const {filter} = queryElementInstanceInspectionRequestBodySchema.parse(await request.json());
		return getResponse(filter);
	});

const mockGetProcessDefinitionEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessDefinition.getUrl({processDefinitionKey: ':processDefinitionKey'}),
	method: endpoints.getProcessDefinition.method,
});

const mockGetProcessStartFormEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessStartForm.getUrl({processDefinitionKey: ':processDefinitionKey'}),
	method: endpoints.getProcessStartForm.method,
});

const mockCreateProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.createProcessInstance.getUrl(),
	method: endpoints.createProcessInstance.method,
});

const mockCreateDocumentsEndpoint = createEndpointMock({
	endpoint: endpoints.createDocuments.getUrl(),
	method: endpoints.createDocuments.method,
});

const mockGetIncidentProcessInstanceStatisticsByErrorEndpoint = createEndpointMock({
	endpoint: endpoints.getIncidentProcessInstanceStatisticsByError.getUrl(),
	method: endpoints.getIncidentProcessInstanceStatisticsByError.method,
});

const mockGetProcessDefinitionInstanceVersionStatisticsEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessDefinitionInstanceVersionStatistics.getUrl(),
	method: endpoints.getProcessDefinitionInstanceVersionStatistics.method,
});

const mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint = createEndpointMock({
	endpoint: endpoints.getIncidentProcessInstanceStatisticsByDefinition.getUrl(),
	method: endpoints.getIncidentProcessInstanceStatisticsByDefinition.method,
});

const mockQueryBatchOperationsEndpoint = createEndpointMock({
	endpoint: endpoints.queryBatchOperations.getUrl(),
	method: endpoints.queryBatchOperations.method,
});

const mockGetBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.getBatchOperation.getUrl({batchOperationKey: ':batchOperationKey'}),
	method: endpoints.getBatchOperation.method,
});

const mockSuspendBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.suspendBatchOperation.getUrl({batchOperationKey: ':batchOperationKey'}),
	method: endpoints.suspendBatchOperation.method,
});

const mockResumeBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.resumeBatchOperation.getUrl({batchOperationKey: ':batchOperationKey'}),
	method: endpoints.resumeBatchOperation.method,
});

const mockCancelBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.cancelBatchOperation.getUrl({batchOperationKey: ':batchOperationKey'}),
	method: endpoints.cancelBatchOperation.method,
});

const mockResolveProcessInstanceIncidentsEndpoint = createEndpointMock({
	endpoint: endpoints.resolveProcessInstanceIncidents.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.resolveProcessInstanceIncidents.method,
});

const mockCancelProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.cancelProcessInstance.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.cancelProcessInstance.method,
});

const mockDeleteProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.deleteProcessInstance.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.deleteProcessInstance.method,
});

const mockModifyProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.modifyProcessInstance.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.modifyProcessInstance.method,
});

const mockSuspendProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.suspendProcessInstance.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.suspendProcessInstance.method,
});

const mockResumeProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.resumeProcessInstance.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.resumeProcessInstance.method,
});

const mockQueryBatchOperationItemsEndpoint = createEndpointMock({
	endpoint: endpoints.queryBatchOperationItems.getUrl(),
	method: endpoints.queryBatchOperationItems.method,
});

const mockQueryProcessInstancesEndpoint = createEndpointMock({
	endpoint: endpoints.queryProcessInstances.getUrl(),
	method: endpoints.queryProcessInstances.method,
});

const mockQueryElementInstancesEndpoint = createEndpointMock({
	endpoint: endpoints.queryElementInstances.getUrl(),
	method: endpoints.queryElementInstances.method,
});

const mockGetElementInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.getElementInstance.getUrl({elementInstanceKey: ':elementInstanceKey'}),
	method: endpoints.getElementInstance.method,
});

const mockUpdateElementInstanceVariablesEndpoint = createEndpointMock({
	endpoint: endpoints.updateElementInstanceVariables.getUrl({elementInstanceKey: ':elementInstanceKey'}),
	method: endpoints.updateElementInstanceVariables.method,
});

const mockQueryAgentInstancesEndpoint = createEndpointMock({
	endpoint: endpoints.queryAgentInstances.getUrl(),
	method: endpoints.queryAgentInstances.method,
});

const mockQueryAgentInstanceHistoryEndpoint = createEndpointMock({
	endpoint: endpoints.queryAgentInstanceHistory.getUrl({agentInstanceKey: ':agentInstanceKey'}),
	method: endpoints.queryAgentInstanceHistory.method,
});

const mockGetProcessInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessInstance.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.getProcessInstance.method,
});

const mockQueryProcessInstanceIncidentsEndpoint = createEndpointMock({
	endpoint: endpoints.queryProcessInstanceIncidents.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.queryProcessInstanceIncidents.method,
});

const mockQueryElementInstanceIncidentsEndpoint = createEndpointMock({
	endpoint: endpoints.queryElementInstanceIncidents.getUrl({elementInstanceKey: ':elementInstanceKey'}),
	method: endpoints.queryElementInstanceIncidents.method,
});

const mockQueryDecisionDefinitionsEndpoint = createEndpointMock({
	endpoint: endpoints.queryDecisionDefinitions.getUrl(),
	method: endpoints.queryDecisionDefinitions.method,
});

const mockResolveIncidentEndpoint = createEndpointMock({
	endpoint: endpoints.resolveIncident.getUrl({incidentKey: ':incidentKey'}),
	method: endpoints.resolveIncident.method,
});

const mockGetIncidentEndpoint = createEndpointMock({
	endpoint: endpoints.getIncident.getUrl({incidentKey: ':incidentKey'}),
	method: endpoints.getIncident.method,
});

const mockUpdateJobEndpoint = createEndpointMock({
	endpoint: endpoints.updateJob.getUrl({jobKey: ':jobKey'}),
	method: endpoints.updateJob.method,
});

const mockQueryDecisionInstancesEndpoint = createEndpointMock({
	endpoint: endpoints.queryDecisionInstances.getUrl(),
	method: endpoints.queryDecisionInstances.method,
});

const mockCreateDecisionInstancesDeletionBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.createDecisionInstancesDeletionBatchOperation.getUrl(),
	method: endpoints.createDecisionInstancesDeletionBatchOperation.method,
});

const mockDeleteResourceEndpoint = createEndpointMock({
	endpoint: endpoints.deleteResource.getUrl({resourceKey: ':resourceKey'}),
	method: endpoints.deleteResource.method,
});

const mockSuspendProcessDefinitionsEndpoint = createEndpointMock({
	endpoint: endpoints.suspendProcessDefinitions.getUrl(),
	method: endpoints.suspendProcessDefinitions.method,
});

const mockResumeProcessDefinitionsEndpoint = createEndpointMock({
	endpoint: endpoints.resumeProcessDefinitions.getUrl(),
	method: endpoints.resumeProcessDefinitions.method,
});

const mockGetDecisionDefinitionXmlEndpoint = createEndpointMock({
	endpoint: endpoints.getDecisionDefinitionXml.getUrl({decisionDefinitionKey: ':decisionDefinitionKey'}),
	method: endpoints.getDecisionDefinitionXml.method,
});

const mockCurrentUserEndpoint = createEndpointMock({
	endpoint: endpoints.getCurrentUser.getUrl(),
	method: endpoints.getCurrentUser.method,
});

const mockLoginCsrfTokenEndpoint = createEndpointMock({
	endpoint: '/login',
	method: 'GET',
});

const mockLoginEndpoint = createEndpointMock({
	endpoint: '/login',
	method: 'POST',
});

const mockLogoutEndpoint = createEndpointMock({
	endpoint: '/logout',
	method: 'POST',
});

const mockSystemConfigurationEndpoint = createEndpointMock({
	endpoint: endpoints.getSystemConfiguration.getUrl(),
	method: endpoints.getSystemConfiguration.method,
});

const mockLicenseEndpoint = createEndpointMock({
	endpoint: endpoints.getLicense.getUrl(),
	method: endpoints.getLicense.method,
});

const mockSaasTokenEndpoint = createEndpointMock({
	endpoint: '/v2/authentication/me/token',
	method: 'GET',
});

const mockC3OrganizationsEndpoint = createEndpointMock({
	endpoint: `https://accounts.${SAAS_AUDIENCE}/external/organizations/my`,
	method: 'GET',
});

const mockC3ClustersEndpoint = createEndpointMock({
	endpoint: `https://console.${SAAS_AUDIENCE}/external/organizations/:organizationId/clusters`,
	method: 'GET',
});

const mockC3NotificationsEndpoint = createEndpointMock({
	endpoint: `https://notifications.${SAAS_AUDIENCE}/notifications/orgs/:organizationId`,
	method: 'GET',
});

const mockC3NotificationEventsEndpoint = createEndpointMock({
	endpoint: `https://notifications.${SAAS_AUDIENCE}/notifications/events`,
	method: 'GET',
});

const mockGetUserTaskEndpoint = createEndpointMock({
	endpoint: endpoints.getUserTask.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.getUserTask.method,
});

const mockGetUserTaskFormEndpoint = createEndpointMock({
	endpoint: endpoints.getUserTaskForm.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.getUserTaskForm.method,
});

const mockQueryVariablesByUserTaskEndpoint = createEndpointMock({
	endpoint: endpoints.queryVariablesByUserTask.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.queryVariablesByUserTask.method,
});

const mockGetDocumentEndpoint = createEndpointMock({
	endpoint: endpoints.getDocument.getUrl({documentId: ':documentId'}),
	method: endpoints.getDocument.method,
});

const mockGetVariableEndpoint = createEndpointMock({
	endpoint: endpoints.getVariable.getUrl({variableKey: ':variableKey'}),
	method: endpoints.getVariable.method,
});

const mockQueryVariableHistoryEndpoint = createEndpointMock({
	endpoint: endpoints.queryVariableHistory.getUrl(),
	method: endpoints.queryVariableHistory.method,
});

const mockGetVariableHistoryItemEndpoint = (variableHistoryItemKey: string) =>
	createEndpointMock({
		endpoint: endpoints.getVariableHistoryItem.getUrl({variableHistoryItemKey}),
		method: endpoints.getVariableHistoryItem.method,
	});

const mockQueryVariablesEndpoint = createEndpointMock({
	endpoint: endpoints.queryVariables.getUrl(),
	method: endpoints.queryVariables.method,
});

const mockGetProcessDefinitionXmlEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessDefinitionXml.getUrl({processDefinitionKey: ':processDefinitionKey'}),
	method: endpoints.getProcessDefinitionXml.method,
});

const mockGetProcessDefinitionXmlByKeyEndpoint = ({xmlByKey}: {xmlByKey: Record<string, string>}) =>
	http.get(endpoints.getProcessDefinitionXml.getUrl({processDefinitionKey: ':processDefinitionKey'}), ({params}) => {
		const xml = xmlByKey[String(params.processDefinitionKey)];
		return xml === undefined ? new HttpResponse(null, {status: 404}) : HttpResponse.text(xml);
	});

const mockGetProcessDefinitionStatisticsEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessDefinitionStatistics.getUrl({
		processDefinitionKey: ':processDefinitionKey',
		statisticName: 'element-instances',
	}),
	method: endpoints.getProcessDefinitionStatistics.method,
});

const mockAssignTaskEndpoint = createEndpointMock({
	endpoint: endpoints.assignTask.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.assignTask.method,
});

const mockUnassignTaskEndpoint = createEndpointMock({
	endpoint: endpoints.unassignTask.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.unassignTask.method,
});

const mockCompleteTaskEndpoint = createEndpointMock({
	endpoint: endpoints.completeTask.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.completeTask.method,
});

const mockQueryUserTaskAuditLogsEndpoint = createEndpointMock({
	endpoint: endpoints.queryUserTaskAuditLogs.getUrl({userTaskKey: ':userTaskKey'}),
	method: endpoints.queryUserTaskAuditLogs.method,
});

const mockGetAuditLogEndpoint = createEndpointMock({
	endpoint: endpoints.getAuditLog.getUrl({auditLogKey: ':auditLogKey'}),
	method: endpoints.getAuditLog.method,
});

const mockGetDecisionInstanceEndpoint = createEndpointMock({
	endpoint: endpoints.getDecisionInstance.getUrl({decisionEvaluationInstanceKey: ':decisionEvaluationInstanceKey'}),
	method: endpoints.getDecisionInstance.method,
});

const mockQueryAuditLogsEndpoint = createEndpointMock({
	endpoint: endpoints.queryAuditLogs.getUrl(),
	method: endpoints.queryAuditLogs.method,
});

const mockGetProcessInstanceCallHierarchyEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessInstanceCallHierarchy.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.getProcessInstanceCallHierarchy.method,
});

const mockGetProcessInstanceWaitStateStatisticsEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessInstanceWaitStateStatistics.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.getProcessInstanceWaitStateStatistics.method,
});

const mockGetProcessInstanceStatisticsEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessInstanceStatistics.getUrl({
		processInstanceKey: ':processInstanceKey',
		statisticName: 'element-instances',
	}),
	method: endpoints.getProcessInstanceStatistics.method,
});

const mockGetProcessInstanceSequenceFlowsEndpoint = createEndpointMock({
	endpoint: endpoints.getProcessInstanceSequenceFlows.getUrl({processInstanceKey: ':processInstanceKey'}),
	method: endpoints.getProcessInstanceSequenceFlows.method,
});

const mockQueryMappingRulesEndpoint = createEndpointMock({
	endpoint: endpoints.queryMappingRules.getUrl(),
	method: endpoints.queryMappingRules.method,
});

const mockGetMappingRuleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.getMappingRule.getUrl({mappingRuleId: ':mappingRuleId'})),
	method: endpoints.getMappingRule.method,
});

const mockCreateMappingRuleEndpoint = createEndpointMock({
	endpoint: endpoints.createMappingRule.getUrl(),
	method: endpoints.createMappingRule.method,
});

const mockUpdateMappingRuleEndpoint = createEndpointMock({
	endpoint: endpoints.updateMappingRule.getUrl({mappingRuleId: ':mappingRuleId'}),
	method: endpoints.updateMappingRule.method,
});

const mockDeleteMappingRuleEndpoint = createEndpointMock({
	endpoint: endpoints.deleteMappingRule.getUrl({mappingRuleId: ':mappingRuleId'}),
	method: endpoints.deleteMappingRule.method,
});

const mockQueryClusterVariablesEndpoint = createEndpointMock({
	endpoint: endpoints.searchClusterVariables.getUrl(),
	method: endpoints.searchClusterVariables.method,
});

const mockGetGlobalClusterVariableEndpoint = createEndpointMock({
	endpoint: endpoints.getGlobalClusterVariable.getUrl({name: ':name'}),
	method: endpoints.getGlobalClusterVariable.method,
});

const mockGetTenantClusterVariableEndpoint = createEndpointMock({
	endpoint: endpoints.getTenantClusterVariable.getUrl({tenantId: ':tenantId', name: ':name'}),
	method: endpoints.getTenantClusterVariable.method,
});

const mockCreateGlobalClusterVariableEndpoint = createEndpointMock({
	endpoint: endpoints.createGlobalClusterVariable.getUrl(),
	method: endpoints.createGlobalClusterVariable.method,
});

const mockCreateTenantClusterVariableEndpoint = createEndpointMock({
	endpoint: endpoints.createTenantClusterVariable.getUrl({tenantId: ':tenantId'}),
	method: endpoints.createTenantClusterVariable.method,
});

const mockUpdateGlobalClusterVariableEndpoint = createEndpointMock({
	endpoint: endpoints.updateGlobalClusterVariable.getUrl({name: ':name'}),
	method: endpoints.updateGlobalClusterVariable.method,
});

const mockDeleteGlobalClusterVariableEndpoint = createEndpointMock({
	endpoint: endpoints.deleteGlobalClusterVariable.getUrl({name: ':name'}),
	method: endpoints.deleteGlobalClusterVariable.method,
});

const mockQueryTenantsEndpoint = createEndpointMock({
	endpoint: endpoints.queryTenants.getUrl(),
	method: endpoints.queryTenants.method,
});

const mockGetTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.getTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.getTenant.method,
});

const mockCreateTenantEndpoint = createEndpointMock({
	endpoint: endpoints.createTenant.getUrl(),
	method: endpoints.createTenant.method,
});

const mockUpdateTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.updateTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.updateTenant.method,
});

const mockDeleteTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.deleteTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.deleteTenant.method,
});

const mockQueryUsersByTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryUsersByTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.queryUsersByTenant.method,
});

const mockQueryGroupsByTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryGroupsByTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.queryGroupsByTenant.method,
});

const mockQueryRolesByTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryRolesByTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.queryRolesByTenant.method,
});

const mockQueryMappingRulesByTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryMappingRulesByTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.queryMappingRulesByTenant.method,
});

const mockQueryClientsByTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryClientsByTenant.getUrl({tenantId: ':tenantId'})),
	method: endpoints.queryClientsByTenant.method,
});

const mockAssignUserToTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.assignUserToTenant.getUrl({tenantId: ':tenantId', username: ':username'})),
	method: endpoints.assignUserToTenant.method,
});

const mockAssignClientToTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.assignClientToTenant.getUrl({tenantId: ':tenantId', clientId: ':clientId'})),
	method: endpoints.assignClientToTenant.method,
});

const mockUnassignUserFromTenantEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.unassignUserFromTenant.getUrl({tenantId: ':tenantId', username: ':username'})),
	method: endpoints.unassignUserFromTenant.method,
});
const mockSearchGlobalTaskListenersEndpoint = createEndpointMock({
	endpoint: endpoints.searchGlobalTaskListeners.getUrl(),
	method: endpoints.searchGlobalTaskListeners.method,
});

const mockGetGlobalTaskListenerEndpoint = createEndpointMock({
	endpoint: endpoints.getGlobalTaskListener.getUrl({id: ':id'}),
	method: endpoints.getGlobalTaskListener.method,
});

const mockCreateGlobalTaskListenerEndpoint = createEndpointMock({
	endpoint: endpoints.createGlobalTaskListener.getUrl(),
	method: endpoints.createGlobalTaskListener.method,
});

const mockUpdateGlobalTaskListenerEndpoint = createEndpointMock({
	endpoint: endpoints.updateGlobalTaskListener.getUrl({id: ':id'}),
	method: endpoints.updateGlobalTaskListener.method,
});

const mockDeleteGlobalTaskListenerEndpoint = createEndpointMock({
	endpoint: endpoints.deleteGlobalTaskListener.getUrl({id: ':id'}),
	method: endpoints.deleteGlobalTaskListener.method,
});

const mockCreateCancellationBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.createCancellationBatchOperation.getUrl(),
	method: endpoints.createCancellationBatchOperation.method,
});

const mockCreateIncidentResolutionBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.createIncidentResolutionBatchOperation.getUrl(),
	method: endpoints.createIncidentResolutionBatchOperation.method,
});

const mockCreateDeletionBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.createDeletionBatchOperation.getUrl(),
	method: endpoints.createDeletionBatchOperation.method,
});

const mockCreateSuspensionBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.suspendProcessInstancesBatchOperation.getUrl(),
	method: endpoints.suspendProcessInstancesBatchOperation.method,
});

const mockCreateResumptionBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.resumeProcessInstancesBatchOperation.getUrl(),
	method: endpoints.resumeProcessInstancesBatchOperation.method,
});

const mockCreateModificationBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.createModificationBatchOperation.getUrl(),
	method: endpoints.createModificationBatchOperation.method,
});

const mockCreateMigrationBatchOperationEndpoint = createEndpointMock({
	endpoint: endpoints.createMigrationBatchOperation.getUrl(),
	method: endpoints.createMigrationBatchOperation.method,
});

const mockQueryUsersEndpoint = createEndpointMock({
	endpoint: endpoints.queryUsers.getUrl(),
	method: endpoints.queryUsers.method,
});

const mockGetUserEndpoint = createEndpointMock({
	endpoint: endpoints.getUser.getUrl({username: ':username'}),
	method: endpoints.getUser.method,
});

const mockCreateUserEndpoint = createEndpointMock({
	endpoint: endpoints.createUser.getUrl(),
	method: endpoints.createUser.method,
});

const mockCreateAdminUserEndpoint = createEndpointMock({
	endpoint: '/v2/setup/user',
	method: 'POST',
});

const mockUpdateUserEndpoint = createEndpointMock({
	endpoint: endpoints.updateUser.getUrl({username: ':username'}),
	method: endpoints.updateUser.method,
});

const mockDeleteUserEndpoint = createEndpointMock({
	endpoint: endpoints.deleteUser.getUrl({username: ':username'}),
	method: endpoints.deleteUser.method,
});

const mockQueryAuthorizationsEndpoint = createEndpointMock({
	endpoint: endpoints.queryAuthorizations.getUrl(),
	method: endpoints.queryAuthorizations.method,
});

const mockGetAuthorizationEndpoint = createEndpointMock({
	endpoint: endpoints.getAuthorization.getUrl({authorizationKey: ':authorizationKey'}),
	method: endpoints.getAuthorization.method,
});

const mockCreateAuthorizationEndpoint = createEndpointMock({
	endpoint: endpoints.createAuthorization.getUrl(),
	method: endpoints.createAuthorization.method,
});

const mockDeleteAuthorizationEndpoint = createEndpointMock({
	endpoint: endpoints.deleteAuthorization.getUrl({authorizationKey: ':authorizationKey'}),
	method: endpoints.deleteAuthorization.method,
});

const mockQueryRolesEndpoint = createEndpointMock({
	endpoint: endpoints.queryRoles.getUrl(),
	method: endpoints.queryRoles.method,
});

const mockQueryGroupsEndpoint = createEndpointMock({
	endpoint: endpoints.queryGroups.getUrl(),
	method: endpoints.queryGroups.method,
});

const mockGetRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.getRole.getUrl({roleId: ':roleId'})),
	method: endpoints.getRole.method,
});

const mockCreateRoleEndpoint = createEndpointMock({
	endpoint: endpoints.createRole.getUrl(),
	method: endpoints.createRole.method,
});

const mockUpdateRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.updateRole.getUrl({roleId: ':roleId'})),
	method: endpoints.updateRole.method,
});

const mockDeleteRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.deleteRole.getUrl({roleId: ':roleId'})),
	method: endpoints.deleteRole.method,
});

const mockQueryUsersByRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryUsersByRole.getUrl({roleId: ':roleId'})),
	method: endpoints.queryUsersByRole.method,
});

const mockQueryGroupsByRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryGroupsByRole.getUrl({roleId: ':roleId'})),
	method: endpoints.queryGroupsByRole.method,
});

const mockQueryMappingRulesByRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryMappingRulesByRole.getUrl({roleId: ':roleId'})),
	method: endpoints.queryMappingRulesByRole.method,
});

const mockQueryClientsByRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryClientsByRole.getUrl({roleId: ':roleId'})),
	method: endpoints.queryClientsByRole.method,
});

const mockAssignUserToRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.assignUserToRole.getUrl({roleId: ':roleId', username: ':username'})),
	method: endpoints.assignUserToRole.method,
});

const mockUnassignUserFromRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.unassignUserFromRole.getUrl({roleId: ':roleId', username: ':username'})),
	method: endpoints.unassignUserFromRole.method,
});

const mockGetGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.getGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.getGroup.method,
});

const mockCreateGroupEndpoint = createEndpointMock({
	endpoint: endpoints.createGroup.getUrl(),
	method: endpoints.createGroup.method,
});

const mockUpdateGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.updateGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.updateGroup.method,
});

const mockDeleteGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.deleteGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.deleteGroup.method,
});

const mockQueryUsersByGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryUsersByGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.queryUsersByGroup.method,
});

const mockQueryClientsByGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryClientsByGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.queryClientsByGroup.method,
});

const mockQueryRolesByGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryRolesByGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.queryRolesByGroup.method,
});

const mockQueryMappingRulesByGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.queryMappingRulesByGroup.getUrl({groupId: ':groupId'})),
	method: endpoints.queryMappingRulesByGroup.method,
});

const mockAssignUserToGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.assignUserToGroup.getUrl({groupId: ':groupId', username: ':username'})),
	method: endpoints.assignUserToGroup.method,
});

const mockUnassignUserFromGroupEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.unassignUserFromGroup.getUrl({groupId: ':groupId', username: ':username'})),
	method: endpoints.unassignUserFromGroup.method,
});

const mockAssignGroupToRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.assignGroupToRole.getUrl({roleId: ':roleId', groupId: ':groupId'})),
	method: endpoints.assignGroupToRole.method,
});

const mockUnassignGroupFromRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.unassignGroupFromRole.getUrl({roleId: ':roleId', groupId: ':groupId'})),
	method: endpoints.unassignGroupFromRole.method,
});

const mockAssignMappingToRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(
		endpoints.assignMappingToRole.getUrl({roleId: ':roleId', mappingRuleId: ':mappingRuleId'}),
	),
	method: endpoints.assignMappingToRole.method,
});

const mockUnassignMappingFromRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(
		endpoints.unassignMappingFromRole.getUrl({roleId: ':roleId', mappingRuleId: ':mappingRuleId'}),
	),
	method: endpoints.unassignMappingFromRole.method,
});

const mockAssignClientToRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.assignClientToRole.getUrl({roleId: ':roleId', clientId: ':clientId'})),
	method: endpoints.assignClientToRole.method,
});

const mockUnassignClientFromRoleEndpoint = createEndpointMock({
	endpoint: decodeURIComponent(endpoints.unassignClientFromRole.getUrl({roleId: ':roleId', clientId: ':clientId'})),
	method: endpoints.unassignClientFromRole.method,
});

export {
	mockCreateCancellationBatchOperationEndpoint,
	mockCreateMigrationBatchOperationEndpoint,
	mockCreateIncidentResolutionBatchOperationEndpoint,
	mockCreateDeletionBatchOperationEndpoint,
	mockCreateSuspensionBatchOperationEndpoint,
	mockCreateResumptionBatchOperationEndpoint,
	mockCreateModificationBatchOperationEndpoint,
	mockCurrentUserEndpoint,
	mockLoginCsrfTokenEndpoint,
	mockLoginEndpoint,
	mockLogoutEndpoint,
	mockSystemConfigurationEndpoint,
	mockLicenseEndpoint,
	mockSaasTokenEndpoint,
	mockC3OrganizationsEndpoint,
	mockC3ClustersEndpoint,
	mockC3NotificationsEndpoint,
	mockC3NotificationEventsEndpoint,
	mockGetUserTaskEndpoint,
	mockGetUserTaskFormEndpoint,
	mockQueryVariablesByUserTaskEndpoint,
	mockGetDocumentEndpoint,
	mockGetVariableEndpoint,
	mockQueryVariableHistoryEndpoint,
	mockGetVariableHistoryItemEndpoint,
	mockQueryVariablesEndpoint,
	mockUpdateElementInstanceVariablesEndpoint,
	mockQueryJobsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessDefinitionXmlByKeyEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockAssignTaskEndpoint,
	mockUnassignTaskEndpoint,
	mockCompleteTaskEndpoint,
	mockQueryUserTaskAuditLogsEndpoint,
	mockGetAuditLogEndpoint,
	mockQueryUserTasksEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessDefinitionsByFilterEndpoint,
	mockQueryMessageSubscriptionsEndpoint,
	mockQueryElementInstanceInspectionEndpoint,
	mockQueryElementInstanceInspectionByFilterEndpoint,
	mockGetProcessDefinitionEndpoint,
	mockGetProcessStartFormEndpoint,
	mockCreateProcessInstanceEndpoint,
	mockCreateDocumentsEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceVersionStatisticsEndpoint,
	mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint,
	mockQueryBatchOperationsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockQueryElementInstancesEndpoint,
	mockGetElementInstanceEndpoint,
	mockQueryAgentInstancesEndpoint,
	mockQueryAgentInstanceHistoryEndpoint,
	mockGetProcessInstanceEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryElementInstanceIncidentsEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockGetBatchOperationEndpoint,
	mockSuspendBatchOperationEndpoint,
	mockResumeBatchOperationEndpoint,
	mockCancelBatchOperationEndpoint,
	mockResolveProcessInstanceIncidentsEndpoint,
	mockCancelProcessInstanceEndpoint,
	mockDeleteProcessInstanceEndpoint,
	mockModifyProcessInstanceEndpoint,
	mockSuspendProcessInstanceEndpoint,
	mockResumeProcessInstanceEndpoint,
	mockGetDecisionInstanceEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryDecisionInstancesEndpoint,
	mockResolveIncidentEndpoint,
	mockGetIncidentEndpoint,
	mockUpdateJobEndpoint,
	mockCreateDecisionInstancesDeletionBatchOperationEndpoint,
	mockGetDecisionDefinitionXmlEndpoint,
	mockDeleteResourceEndpoint,
	mockSuspendProcessDefinitionsEndpoint,
	mockResumeProcessDefinitionsEndpoint,
	mockQueryAuditLogsEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockGetProcessInstanceSequenceFlowsEndpoint,
	mockQueryMappingRulesEndpoint,
	mockCreateMappingRuleEndpoint,
	mockUpdateMappingRuleEndpoint,
	mockDeleteMappingRuleEndpoint,
	mockGetMappingRuleEndpoint,
	mockQueryUsersEndpoint,
	mockQueryAuthorizationsEndpoint,
	mockGetAuthorizationEndpoint,
	mockCreateAuthorizationEndpoint,
	mockDeleteAuthorizationEndpoint,
	mockQueryRolesEndpoint,
	mockGetRoleEndpoint,
	mockCreateRoleEndpoint,
	mockUpdateRoleEndpoint,
	mockDeleteRoleEndpoint,
	mockQueryUsersByRoleEndpoint,
	mockQueryGroupsByRoleEndpoint,
	mockQueryMappingRulesByRoleEndpoint,
	mockQueryClientsByRoleEndpoint,
	mockAssignUserToRoleEndpoint,
	mockUnassignUserFromRoleEndpoint,
	mockAssignGroupToRoleEndpoint,
	mockUnassignGroupFromRoleEndpoint,
	mockAssignMappingToRoleEndpoint,
	mockUnassignMappingFromRoleEndpoint,
	mockAssignClientToRoleEndpoint,
	mockUnassignClientFromRoleEndpoint,
	mockQueryGroupsEndpoint,
	mockGetUserEndpoint,
	mockCreateUserEndpoint,
	mockCreateAdminUserEndpoint,
	mockUpdateUserEndpoint,
	mockDeleteUserEndpoint,
	mockGetGroupEndpoint,
	mockCreateGroupEndpoint,
	mockUpdateGroupEndpoint,
	mockDeleteGroupEndpoint,
	mockQueryUsersByGroupEndpoint,
	mockQueryClientsByGroupEndpoint,
	mockQueryRolesByGroupEndpoint,
	mockQueryMappingRulesByGroupEndpoint,
	mockAssignUserToGroupEndpoint,
	mockUnassignUserFromGroupEndpoint,
	mockQueryClusterVariablesEndpoint,
	mockGetGlobalClusterVariableEndpoint,
	mockGetTenantClusterVariableEndpoint,
	mockCreateGlobalClusterVariableEndpoint,
	mockCreateTenantClusterVariableEndpoint,
	mockUpdateGlobalClusterVariableEndpoint,
	mockDeleteGlobalClusterVariableEndpoint,
	mockQueryTenantsEndpoint,
	mockGetTenantEndpoint,
	mockCreateTenantEndpoint,
	mockUpdateTenantEndpoint,
	mockDeleteTenantEndpoint,
	mockQueryUsersByTenantEndpoint,
	mockQueryGroupsByTenantEndpoint,
	mockQueryRolesByTenantEndpoint,
	mockQueryMappingRulesByTenantEndpoint,
	mockQueryClientsByTenantEndpoint,
	mockAssignUserToTenantEndpoint,
	mockAssignClientToTenantEndpoint,
	mockUnassignUserFromTenantEndpoint,
	mockSearchGlobalTaskListenersEndpoint,
	mockGetGlobalTaskListenerEndpoint,
	mockCreateGlobalTaskListenerEndpoint,
	mockUpdateGlobalTaskListenerEndpoint,
	mockDeleteGlobalTaskListenerEndpoint,
};
