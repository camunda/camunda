/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {expectAfterRetries} from '#/pw-modules/expect-after-retries';
import {HttpResponse} from 'msw';
import {
	mockCurrentUserEndpoint,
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
import {createIncidentProcessInstanceStatisticsByError} from '#/shared-test-modules/api-mocks/incident-statistics';
import {createQueryProcessDefinitionsResponse} from '#/shared-test-modules/api-mocks/process-definitions';

const STATS_WITH_INSTANCES = createPaginatedResponse({
	items: [
		createProcessDefinitionInstanceStatistics({
			processDefinitionId: 'process-1',
			latestProcessDefinitionName: 'Process One',
			activeInstancesWithoutIncidentCount: 10,
			activeInstancesWithIncidentCount: 3,
		}),
	],
	page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
});

const INCIDENTS_WITH_ERRORS = createPaginatedResponse({
	items: [
		createIncidentProcessInstanceStatisticsByError({
			errorHashCode: 1,
			errorMessage: 'Payment gateway request timed out',
			activeInstancesWithErrorCount: 5,
		}),
	],
	page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
});

test.beforeEach(({network}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
	);
});

test.describe('Operate Dashboard DS preview (/operate-preview)', () => {
	test('should render the shell with both list tiles when there are running instances', async ({
		network,
		operatePreviewPage,
		page,
	}) => {
		network.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(STATS_WITH_INSTANCES),
			}),
			// The incidents tile's column header only renders once it has rows to
			// show; an empty response falls back to the "processes are healthy"
			// state instead, so use real data here too to assert the tile itself.
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(INCIDENTS_WITH_ERRORS),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
		);

		await operatePreviewPage.goto();

		await expect(operatePreviewPage.heading).toBeAttached();
		await expect(page).toHaveTitle('Operate: Dashboard');
		await expect(operatePreviewPage.metricPanel).toBeAttached();
		await expect(operatePreviewPage.processesByNameTile).toBeVisible();
		await expect(operatePreviewPage.incidentsByErrorTile).toBeVisible();
	});

	test('should render the no-instances empty state when there are no running instances', async ({
		network,
		operatePreviewPage,
	}) => {
		network.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
		);

		await operatePreviewPage.goto();

		await expect(operatePreviewPage.incidentsByErrorTile).not.toBeAttached();
		await expect(operatePreviewPage.noInstancesEmptyState).toBeVisible();
		await expect(operatePreviewPage.noInstancesLearnMoreLink).toBeVisible();
		await expect(operatePreviewPage.noInstancesModelerButton).not.toBeAttached();
	});

	test('should render the go-to-modeler button in the empty state when the user has a modeler link', async ({
		network,
		operatePreviewPage,
	}) => {
		network.use(
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(
					createCurrentUser({authorizedComponents: ['operate'], c8Links: {modeler: 'https://modeler.example.com'}}),
				),
			}),
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
		);

		await operatePreviewPage.goto();

		await expect(operatePreviewPage.noInstancesModelerButton).toBeVisible();
		await expect(operatePreviewPage.noInstancesModelerButton).toHaveAttribute('href', 'https://modeler.example.com');
	});

	test('should show real process rows and real incident rows', async ({network, operatePreviewPage}) => {
		network.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(STATS_WITH_INSTANCES),
			}),
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(INCIDENTS_WITH_ERRORS),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
		);

		await operatePreviewPage.goto();

		await expect(operatePreviewPage.processesByNameRow('Process One')).toBeVisible();
		await expect(operatePreviewPage.incidentsByErrorRow('Payment gateway request timed out')).toBeVisible();
	});

	test('should keep the Dashboard visible when the process statistics fail', async ({
		network,
		page,
		operatePreviewPage,
	}) => {
		network.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: new HttpResponse(null, {status: 500}),
			}),
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(INCIDENTS_WITH_ERRORS),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
		);

		await page.clock.install();
		await operatePreviewPage.goto();

		await expectAfterRetries(page, operatePreviewPage.metricPanel.getByText('Process statistics could not be fetched'));
		await expect(operatePreviewPage.processesByNameTile).toBeVisible();
		await expect(operatePreviewPage.incidentsByErrorRow('Payment gateway request timed out')).toBeVisible();
	});
});
