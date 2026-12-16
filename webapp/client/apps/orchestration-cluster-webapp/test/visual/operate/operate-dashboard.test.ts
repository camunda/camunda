/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockCurrentUserEndpoint,
	mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockLicenseEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createProcessDefinitionInstanceStatistics} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {
	createIncidentProcessInstanceStatisticsByDefinition,
	createIncidentProcessInstanceStatisticsByError,
} from '#/shared-test-modules/api-mocks/incident-statistics';
import {createQueryProcessDefinitionsResponse} from '#/shared-test-modules/api-mocks/process-definitions';

test.beforeEach(({network}) => {
	network.use(
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
	);
});

test('should match the no-instances empty state snapshot', async ({network, operateDashboardPage, page}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
	);

	await operateDashboardPage.goto();
	await expect(operateDashboardPage.noInstancesEmptyState).toBeVisible();

	await expect(page).toHaveScreenshot();
});

test('should match the no-instances empty state snapshot with a modeler link', async ({
	network,
	operateDashboardPage,
	page,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(
				createCurrentUser({authorizedComponents: ['operate'], c8Links: {modeler: 'https://modeler.example.com'}}),
			),
		}),
	);

	await operateDashboardPage.goto();
	await expect(operateDashboardPage.noInstancesModelerButton).toBeVisible();

	await expect(page).toHaveScreenshot();
});

test('should match the list tiles snapshot with real process rows and real incident rows', async ({
	network,
	operateDashboardPage,
	page,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createProcessDefinitionInstanceStatistics({
							processDefinitionId: 'process-1',
							activeInstancesWithoutIncidentCount: 10,
							activeInstancesWithIncidentCount: 3,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createIncidentProcessInstanceStatisticsByError({
							errorHashCode: 1,
							errorMessage: 'Payment gateway request timed out',
							activeInstancesWithErrorCount: 5,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockQueryProcessDefinitionsEndpoint({successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse())}),
	);

	await operateDashboardPage.goto();
	await expect(operateDashboardPage.processesByNameRow('My Process')).toBeVisible();
	await expect(operateDashboardPage.incidentsByErrorRow('Payment gateway request timed out')).toBeVisible();

	await expect(page).toHaveScreenshot();
});

test('should match the incidents by error definitions drill-down snapshot', async ({
	network,
	operateDashboardPage,
	page,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createProcessDefinitionInstanceStatistics({
							processDefinitionId: 'process-1',
							activeInstancesWithoutIncidentCount: 10,
							activeInstancesWithIncidentCount: 3,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createIncidentProcessInstanceStatisticsByError({
							errorHashCode: 1,
							errorMessage: 'Payment gateway request timed out',
							activeInstancesWithErrorCount: 5,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockQueryProcessDefinitionsEndpoint({successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse())}),
		mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createIncidentProcessInstanceStatisticsByDefinition({
							processDefinitionId: 'process-1',
							processDefinitionName: 'My Process',
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
	);

	await operateDashboardPage.goto();
	await expect(operateDashboardPage.incidentsByErrorRow('Payment gateway request timed out')).toBeVisible();

	await operateDashboardPage.expandIncidentRowButton.click();
	await expect(operateDashboardPage.expandedRowDetail.getByText('My Process', {exact: false})).toBeVisible();

	await expect(page).toHaveScreenshot();
});

test('should match the healthy processes empty state snapshot', async ({network, operateDashboardPage, page}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createProcessDefinitionInstanceStatistics({
							processDefinitionId: 'process-1',
							activeInstancesWithoutIncidentCount: 10,
							activeInstancesWithIncidentCount: 0,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockQueryProcessDefinitionsEndpoint({successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse())}),
	);

	await operateDashboardPage.goto();
	await expect(operateDashboardPage.healthyProcessesEmptyState).toBeVisible();

	await expect(page).toHaveScreenshot();
});
