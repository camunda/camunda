/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Delete finished instances" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/delete-finished-instances/
 *
 * delete-finished-instances.png (batch deletion of process instances) and
 * delete-finished-instances-decisions.png (batch deletion of decision instances) are not generated yet.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import type {ElementInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceSequenceFlowsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createProcessDefinitionStatistic} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {advanceFixedTime} from './advance-fixed-time';
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {ORDER_PROCESS_DEFINITIONS} from './order-process-definitions';
import {ORDER_PROCESS_INSTANCES} from './order-process-instances';
import {processDefinitionsHandler} from './process-definitions-handler';
import {waitForAnimations} from './wait-for-animations';

const ORDER_PROCESS_XML = readResource('orderProcess.bpmn');
const PROCESS_INSTANCE_KEY = '225179981395430';

const FINISHED_ORDER_PROCESS_INSTANCES = ORDER_PROCESS_INSTANCES.map((instance) => ({
	...instance,
	state: 'COMPLETED' as const,
	endDate: '2023-09-29T15:16:11.684+0000',
}));

const completedElementInstance = (
	elementInstanceKey: string,
	elementId: string,
	elementName: string,
	type: ElementInstance['type'],
) =>
	createElementInstance({
		elementInstanceKey,
		processInstanceKey: PROCESS_INSTANCE_KEY,
		processDefinitionKey: '2251799813694848',
		processDefinitionId: 'orderProcess',
		elementId,
		elementName,
		type,
		state: 'COMPLETED',
		startDate: '2023-08-14T05:45:17.331+0000',
		endDate: '2023-08-14T05:45:17.331+0000',
	});

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(ORDER_PROCESS_XML)}));
});

test.describe('delete-finished-instances', () => {
	test('delete-finished-instances-single-row', async ({network, operatePreviewProcessesPage, page}) => {
		network.use(
			processDefinitionsHandler(ORDER_PROCESS_DEFINITIONS),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: FINISHED_ORDER_PROCESS_INSTANCES}),
				),
			}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json({
					items: [
						createProcessDefinitionStatistic({
							elementId: 'EndEvent_042s0oc',
							completed: FINISHED_ORDER_PROCESS_INSTANCES.length,
						}),
					],
				}),
			}),
		);

		await operatePreviewProcessesPage.goto('?completed=true&canceled=true&process=orderProcess&version=1');
		await expect(operatePreviewProcessesPage.diagramElement('checkPayment')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessesPage.stateOverlay('Completed: 20')).toBeVisible();
		await expect(operatePreviewProcessesPage.instanceDeleteButton('2251799813954300')).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'delete-finished-instances',
				fileName: 'delete-finished-instances-single-row.png',
			}),
		});
	});

	test('delete-finished-instances-detail-page', async ({network, operatePreviewProcessInstancePage, page}) => {
		network.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({
						processInstanceKey: PROCESS_INSTANCE_KEY,
						processDefinitionKey: '2251799813694848',
						processDefinitionId: 'orderProcess',
						processDefinitionName: 'Order process',
						startDate: '2023-10-02T06:10:47.979+0000',
						endDate: '2023-10-02T06:15:48.042+0000',
						state: 'COMPLETED',
					}),
				),
			}),
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryElementInstancesResponse([
						completedElementInstance('2251799813687146', 'StartEvent_1', 'Order received', 'START_EVENT'),
						completedElementInstance('2251799813687150', 'checkPayment', 'Check payment', 'SERVICE_TASK'),
						completedElementInstance(
							'2251799813687151',
							'ExclusiveGateway_1qqmrb8',
							'Payment OK?',
							'EXCLUSIVE_GATEWAY',
						),
						completedElementInstance('2251799813687153', 'EndEvent_042s0oc', 'EndEvent_042s0oc', 'END_EVENT'),
					]),
				),
			}),
			mockGetProcessInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json({
					items: [createProcessDefinitionStatistic({elementId: 'EndEvent_042s0oc', completed: 1})],
				}),
			}),
			mockGetProcessInstanceSequenceFlowsEndpoint({
				successResponse: HttpResponse.json({
					items: ['SequenceFlow_0j6tsnn', 'SequenceFlow_1s6g17c', 'SequenceFlow_1dq2rqw', 'SequenceFlow_19klrd3'].map(
						(elementId) => ({
							processInstanceKey: PROCESS_INSTANCE_KEY,
							elementId,
							tenantId: '<default>',
							processDefinitionId: '',
							processDefinitionKey: '',
							sequenceFlowId: '',
						}),
					),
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
								processInstanceKey: '2251799813687144',
								scopeKey: '2251799813687144',
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_KEY);
		await expect(operatePreviewProcessInstancePage.action('Delete', PROCESS_INSTANCE_KEY)).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramElement('checkPayment')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessInstancePage.stateOverlay('Completed: 1')).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'delete-finished-instances',
				fileName: 'delete-finished-instances-detail-page.png',
			}),
		});
	});
});
