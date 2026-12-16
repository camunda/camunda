/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Process instance migration" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/process-instance-migration/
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
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {ORDER_PROCESS_DEFINITIONS} from './order-process-definitions';
import {ORDER_PROCESS_INSTANCES} from './order-process-instances';
import {processDefinitionsHandler} from './process-definitions-handler';
import {waitForAnimations} from './wait-for-animations';

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		processDefinitionsHandler(ORDER_PROCESS_DEFINITIONS),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: ORDER_PROCESS_INSTANCES})),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(readResource('orderProcess_v3.bpmn'))}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [createProcessDefinitionStatistic({elementId: 'checkPayment', active: 20})],
			}),
		}),
	);
});

test.describe('process-instance-migration', () => {
	test('process-instance-migration', async ({network, operatePreviewProcessesPage, page}) => {
		await operatePreviewProcessesPage.goto(
			'?process=orderProcess&version=1&active=true&incidents=false&canceled=false&completed=false',
		);
		await expect(operatePreviewProcessesPage.diagramElement('checkPayment')).toBeVisible();
		await operatePreviewProcessesPage.instanceSelectionCell('2251799813954303').click();
		await operatePreviewProcessesPage.instanceSelectionCell('2251799813954304').click();
		await operatePreviewProcessesPage.instanceSelectionCell('2251799813954305').click();
		await expect(operatePreviewProcessesPage.migrateButton).toBeEnabled();

		network.use(
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(readResource('orderProcess_v2.bpmn'))}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json({
					items: [createProcessDefinitionStatistic({elementId: 'checkPayment', active: 3})],
				}),
			}),
		);

		await operatePreviewProcessesPage.migrateButton.click();
		await operatePreviewProcessesPage.migrationContinueButton.click();
		await expect(operatePreviewProcessesPage.migrationTargetProcessCombobox).toHaveText('Order process');

		const mappedElements = ['Check payment', 'Request for payment', 'Ship Articles'].map((name) =>
			operatePreviewProcessesPage.migrationTargetElement(name),
		);
		await Promise.all(mappedElements.map((element) => expect(element).toBeVisible()));

		await addCallouts(page, [{label: 'Target elements', target: mappedElements, side: 'left', distance: 64}]);

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'process-instance-migration',
				fileName: 'process-instance-migration.png',
			}),
		});
	});
});
