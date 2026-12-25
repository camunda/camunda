/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import {
	mockCurrentUserEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceSequenceFlowsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockLicenseEndpoint,
	mockQueryAgentInstancesEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryBatchOperationsEndpoint,
	mockQueryDecisionInstancesEndpoint,
	mockQueryElementInstanceInspectionEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryJobsEndpoint,
	mockQueryMessageSubscriptionsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockQueryUserTasksEndpoint,
	mockQueryVariablesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';

function operateBaseHandlers() {
	const empty = () => HttpResponse.json(createPaginatedResponse());

	return [
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({username: 'demo', displayName: 'demo'})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense({validLicense: false})),
		}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({successResponse: empty()}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({successResponse: empty()}),
		mockQueryProcessDefinitionsEndpoint({successResponse: empty()}),
		mockQueryProcessInstancesEndpoint({successResponse: empty()}),
		mockGetProcessDefinitionStatisticsEndpoint({successResponse: HttpResponse.json({items: []})}),
		mockQueryBatchOperationsEndpoint({successResponse: empty()}),
		mockQueryBatchOperationItemsEndpoint({successResponse: empty()}),
		mockGetProcessInstanceCallHierarchyEndpoint({successResponse: HttpResponse.json([])}),
		mockGetProcessInstanceWaitStateStatisticsEndpoint({successResponse: empty()}),
		mockQueryProcessInstanceIncidentsEndpoint({successResponse: empty()}),
		mockGetProcessInstanceStatisticsEndpoint({successResponse: HttpResponse.json({items: []})}),
		mockGetProcessInstanceSequenceFlowsEndpoint({successResponse: HttpResponse.json({items: []})}),
		mockQueryAgentInstancesEndpoint({successResponse: empty()}),
		mockQueryElementInstancesEndpoint({successResponse: empty()}),
		mockQueryVariablesEndpoint({successResponse: empty()}),
		mockQueryJobsEndpoint({successResponse: empty()}),
		mockQueryUserTasksEndpoint({successResponse: empty()}),
		mockQueryDecisionInstancesEndpoint({successResponse: empty()}),
		mockQueryMessageSubscriptionsEndpoint({successResponse: empty()}),
		mockQueryElementInstanceInspectionEndpoint({successResponse: empty()}),
		mockQueryAuditLogsEndpoint({successResponse: empty()}),
	];
}

export {operateBaseHandlers};
