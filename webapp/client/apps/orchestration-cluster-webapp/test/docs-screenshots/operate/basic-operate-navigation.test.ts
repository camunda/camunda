/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Basic Operate navigation" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/basic-operate-navigation/
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceSequenceFlowsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createProcessDefinitionStatistic} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {advanceFixedTime} from './advance-fixed-time';
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {waitForAnimations} from './wait-for-animations';

const PROCESS_INSTANCE_KEY = '225179981395430';

const RUNNING_ORDER_PROCESS_INSTANCE = createProcessInstance({
	processInstanceKey: PROCESS_INSTANCE_KEY,
	processDefinitionKey: '2251799813686165',
	processDefinitionId: 'orderProcess',
	processDefinitionName: 'Order process',
	startDate: '2023-08-14T05:45:17.331+0000',
	tenantId: '',
});

const RUNNING_ORDER_PROCESS_ELEMENT_INSTANCES = [
	createElementInstance({
		elementInstanceKey: '2251799813687146',
		processInstanceKey: PROCESS_INSTANCE_KEY,
		processDefinitionKey: '2251799813694848',
		processDefinitionId: 'orderProcess',
		elementId: 'StartEvent_1',
		elementName: 'Order received',
		type: 'START_EVENT',
		state: 'COMPLETED',
		startDate: '2023-08-14T05:45:17.331+0000',
		endDate: '2023-08-14T05:45:17.331+0000',
	}),
	createElementInstance({
		elementInstanceKey: '2251799813687150',
		processInstanceKey: PROCESS_INSTANCE_KEY,
		processDefinitionKey: '2251799813694848',
		processDefinitionId: 'orderProcess',
		elementId: 'checkPayment',
		elementName: 'Check payment',
		type: 'SERVICE_TASK',
		state: 'ACTIVE',
		startDate: '2023-08-14T05:45:17.331+0000',
	}),
];

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json(RUNNING_ORDER_PROCESS_INSTANCE)}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(readResource('orderProcess.bpmn'))}),
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryElementInstancesResponse(RUNNING_ORDER_PROCESS_ELEMENT_INSTANCES)),
		}),
		mockGetProcessInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [createProcessDefinitionStatistic({elementId: 'checkPayment', active: 1})],
			}),
		}),
		mockGetProcessInstanceSequenceFlowsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					{
						processInstanceKey: PROCESS_INSTANCE_KEY,
						elementId: 'SequenceFlow_0j6tsnn',
						tenantId: '',
						processDefinitionId: '',
						processDefinitionKey: '',
						sequenceFlowId: '',
					},
				],
			}),
		}),
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createVariable({
							variableKey: '2251799813687144-signalNumber',
							name: 'orderNumber',
							value: '47',
							tenantId: '',
							processInstanceKey: '2251799813687144',
							scopeKey: '2251799813687144',
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
	);
});

test.describe('basic-operate-navigation', () => {
	test('basic-operate-navigation', async ({operatePreviewProcessInstancePage, page}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_KEY);
		await expect(operatePreviewProcessInstancePage.diagramElement('checkPayment')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.historyItem('Check payment')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessInstancePage.stateOverlay('Active: 1')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.variableByName('orderNumber')).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'basic-operate-navigation',
				fileName: 'basic-operate-navigation.png',
			}),
		});
	});
});
