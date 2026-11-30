/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Resolve incidents and update variables" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/resolve-incidents-update-variables/
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import type {ElementInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceSequenceFlowsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createProcessDefinitionStatistic} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createIncident} from '#/shared-test-modules/api-mocks/incidents';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {advanceFixedTime} from './advance-fixed-time';
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {waitForAnimations} from './wait-for-animations';

const PROCESS_INSTANCE_KEY = '2251799813725328';
const PROCESS_DEFINITION_KEY = '2251799813688192';

const elementInstance = (
	elementInstanceKey: string,
	elementId: string,
	elementName: string,
	type: ElementInstance['type'],
	state: ElementInstance['state'],
	startDate: string,
	endDate: string | null,
) =>
	createElementInstance({
		elementInstanceKey,
		processInstanceKey: PROCESS_INSTANCE_KEY,
		processDefinitionKey: PROCESS_DEFINITION_KEY,
		processDefinitionId: 'order-process',
		elementId,
		elementName,
		type,
		state,
		hasIncident: state === 'ACTIVE',
		startDate,
		endDate,
	});

const INCIDENT = createIncident({
	incidentKey: '2251799813725380',
	processDefinitionId: 'order-process',
	processDefinitionKey: PROCESS_DEFINITION_KEY,
	processInstanceKey: PROCESS_INSTANCE_KEY,
	errorMessage:
		"failed to evaluate expression 'orderValue >= 100': ValString(99) can not be compared to ValNumber(100)",
	errorType: 'EXTRACT_VALUE_ERROR',
	elementId: 'Gateway_1qlqb7o',
	elementInstanceKey: '2251799813725374',
	creationTime: '2023-09-29T07:16:57.379+0000',
	jobKey: null,
});

const VARIABLES = [
	['orderId', '"1234"'],
	['orderValue', '"99"'],
].map(([name = '', value = '']) =>
	createVariable({
		variableKey: `${PROCESS_INSTANCE_KEY}-${name}`,
		name,
		value,
		processInstanceKey: PROCESS_INSTANCE_KEY,
		scopeKey: PROCESS_INSTANCE_KEY,
	}),
);

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		mockGetProcessInstanceEndpoint({
			successResponse: HttpResponse.json(
				createProcessInstance({
					processInstanceKey: PROCESS_INSTANCE_KEY,
					processDefinitionKey: PROCESS_DEFINITION_KEY,
					processDefinitionId: 'order-process',
					processDefinitionName: 'order-process',
					processDefinitionVersion: 2,
					startDate: '2023-08-14T05:47:07.376+0000',
					hasIncident: true,
				}),
			),
		}),
		mockGetProcessDefinitionXmlEndpoint({
			successResponse: HttpResponse.text(readResource('orderProcessWithIncident.bpmn')),
		}),
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstancesResponse([
					elementInstance(
						'2251799813725332',
						'order-placed',
						'Order Placed',
						'START_EVENT',
						'COMPLETED',
						'2023-09-29T07:16:22.701+0000',
						'2023-09-29T07:16:22.701+0000',
					),
					elementInstance(
						'2251799813725334',
						'Activity_0c23arx',
						'Initiate Payment',
						'SERVICE_TASK',
						'COMPLETED',
						'2023-09-29T07:16:22.701+0000',
						'2023-09-29T07:16:38.328+0000',
					),
					elementInstance(
						'2251799813725352',
						'Event_0kuuclk',
						'Payment Received',
						'INTERMEDIATE_CATCH_EVENT',
						'COMPLETED',
						'2023-09-29T07:16:38.328+0000',
						'2023-09-29T07:16:57.379+0000',
					),
					elementInstance(
						'2251799813725374',
						'Gateway_1qlqb7o',
						'Order Value?',
						'EXCLUSIVE_GATEWAY',
						'ACTIVE',
						'2023-09-29T07:16:57.379+0000',
						null,
					),
				]),
			),
		}),
		mockGetProcessInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					createProcessDefinitionStatistic({elementId: 'Activity_0c23arx', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'Event_0kuuclk', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'Gateway_1qlqb7o', incidents: 1}),
					createProcessDefinitionStatistic({elementId: 'order-placed', completed: 1}),
				],
			}),
		}),
		mockGetProcessInstanceSequenceFlowsEndpoint({
			successResponse: HttpResponse.json({
				items: ['Flow_09wy0mk', 'Flow_0biglsj', 'Flow_1wtuk91'].map((elementId) => ({
					processInstanceKey: PROCESS_INSTANCE_KEY,
					elementId,
					tenantId: '<default>',
					processDefinitionId: 'order-process',
					processDefinitionKey: PROCESS_DEFINITION_KEY,
					sequenceFlowId: '',
				})),
			}),
		}),
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: VARIABLES,
					page: {totalItems: VARIABLES.length, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockQueryProcessInstanceIncidentsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [INCIDENT],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
	);
});

test.describe('resolve-incidents-update-variables', () => {
	test('resolve-incidents-update-variables', async ({operatePreviewProcessInstancePage, page}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_KEY, '/incidents');
		await expect(operatePreviewProcessInstancePage.incidentRow(INCIDENT.errorMessage)).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramElement('Gateway_1qlqb7o')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessInstancePage.stateOverlay('Incidents: 1')).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'resolve-incidents-update-variables',
				fileName: 'resolve-incidents-update-variables.png',
			}),
		});
	});
});
