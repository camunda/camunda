/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Introduction to Operate" docs page:
 * https://docs.camunda.io/docs/next/components/operate/operate-introduction/
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createIncidentProcessInstanceStatisticsByError} from '#/shared-test-modules/api-mocks/incident-statistics';
import {createProcessDefinitionInstanceStatistics} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {operateBaseHandlers} from './operate-base-handlers';
import {waitForAnimations} from './wait-for-animations';

const INCIDENTS_BY_ERROR = [
	{errorMessage: 'Cannot connect to server delivery05', count: 8},
	{errorMessage: 'Loan request does not contain all the required data', count: 4},
	{errorMessage: 'No space left on device.', count: 2},
].map(({errorMessage, count}, index) =>
	createIncidentProcessInstanceStatisticsByError({
		errorHashCode: 2101 + index,
		errorMessage,
		activeInstancesWithErrorCount: count,
	}),
);

const PROCESS_DEFINITION_STATISTICS = [
	createProcessDefinitionInstanceStatistics({
		processDefinitionId: 'orderProcess',
		latestProcessDefinitionName: 'Order process',
		activeInstancesWithIncidentCount: 5,
		activeInstancesWithoutIncidentCount: 180,
		hasMultipleVersions: true,
	}),
	createProcessDefinitionInstanceStatistics({
		processDefinitionId: 'invoice',
		latestProcessDefinitionName: 'DMN invoice',
		activeInstancesWithIncidentCount: 4,
		activeInstancesWithoutIncidentCount: 120,
	}),
	createProcessDefinitionInstanceStatistics({
		processDefinitionId: 'call-activity-process',
		latestProcessDefinitionName: 'Call Activity Process',
		activeInstancesWithIncidentCount: 3,
		activeInstancesWithoutIncidentCount: 95,
	}),
	createProcessDefinitionInstanceStatistics({
		processDefinitionId: 'flightRegistration',
		latestProcessDefinitionName: 'Flight registration',
		activeInstancesWithIncidentCount: 2,
		activeInstancesWithoutIncidentCount: 60,
		hasMultipleVersions: true,
	}),
	createProcessDefinitionInstanceStatistics({
		processDefinitionId: 'eventBasedGatewayProcess',
		latestProcessDefinitionName: 'Event based gateway with timer start',
		activeInstancesWithIncidentCount: 0,
		activeInstancesWithoutIncidentCount: 45,
		hasMultipleVersions: true,
	}),
];

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: PROCESS_DEFINITION_STATISTICS,
					page: {
						totalItems: PROCESS_DEFINITION_STATISTICS.length,
						startCursor: null,
						endCursor: null,
						hasMoreTotalItems: false,
					},
				}),
			),
		}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: INCIDENTS_BY_ERROR,
					page: {totalItems: INCIDENTS_BY_ERROR.length, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
	);
});

test.describe('operate-introduction', () => {
	test('operate-introduction', async ({operateDashboardPage, page}) => {
		await operateDashboardPage.goto();
		await expect(operateDashboardPage.heading).toBeVisible();
		await expect(
			operateDashboardPage.instancesByProcessLink(/Order process – 185 instances in 2\+ versions/),
		).toBeVisible();
		await expect(operateDashboardPage.incidentsByErrorLink('Cannot connect to server delivery05')).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'operate-introduction',
				fileName: 'operate-introduction.png',
			}),
		});
	});
});
