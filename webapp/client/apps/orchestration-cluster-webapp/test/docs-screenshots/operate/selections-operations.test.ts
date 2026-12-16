/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Selections and operations" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/selections-operations/
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProcessDefinitionStatistic} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {addCallouts} from '../callouts';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {advanceFixedTime} from './advance-fixed-time';
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {ORDER_PROCESS_DEFINITIONS} from './order-process-definitions';
import {ORDER_PROCESS_INSTANCES} from './order-process-instances';
import {processDefinitionsHandler} from './process-definitions-handler';
import {waitForAnimations} from './wait-for-animations';

const INCIDENT_INSTANCE_KEYS = ['2251799813954301', '2251799813954302', '2251799813954303'];
const INSTANCES = ORDER_PROCESS_INSTANCES.map((instance) => ({
	...instance,
	hasIncident: INCIDENT_INSTANCE_KEYS.includes(instance.processInstanceKey),
}));

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		processDefinitionsHandler(ORDER_PROCESS_DEFINITIONS),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: INSTANCES})),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(readResource('orderProcess.bpmn'))}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					createProcessDefinitionStatistic({
						elementId: 'checkPayment',
						active: ORDER_PROCESS_INSTANCES.length - INCIDENT_INSTANCE_KEYS.length,
						incidents: INCIDENT_INSTANCE_KEYS.length,
					}),
				],
			}),
		}),
	);
});

test.describe('selections-operations', () => {
	test('selections-operations', async ({operatePreviewProcessesPage, page}) => {
		await operatePreviewProcessesPage.goto('?active=true&incidents=true&process=orderProcess&version=1');
		await expect(operatePreviewProcessesPage.processCombobox).toHaveText('Order process');
		await expect(operatePreviewProcessesPage.diagramElement('checkPayment')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessesPage.stateOverlay('Incidents: 3')).toBeVisible();
		await expect(operatePreviewProcessesPage.stateOverlay('Active: 17')).toBeVisible();

		await operatePreviewProcessesPage.instanceSelectionCell('2251799813954301').click();
		await operatePreviewProcessesPage.instanceSelectionCell('2251799813954302').click();
		await operatePreviewProcessesPage.instanceSelectionCell('2251799813954303').click();
		await expect(operatePreviewProcessesPage.batchRetryButton).toBeEnabled();

		await addCallouts(page, [
			{label: 'Retry', target: operatePreviewProcessesPage.batchRetryButton, side: 'top', distance: 24},
		]);

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'selections-operations',
				fileName: 'selections-operations.png',
			}),
		});
	});
});
