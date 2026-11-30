/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "View wait states" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/view-wait-states/
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceSequenceFlowsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockQueryElementInstanceInspectionEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createProcessDefinitionStatistic} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {
	createElementInstanceInspection,
	createQueryElementInstanceInspectionResponse,
} from '#/shared-test-modules/api-mocks/element-instance-inspection';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {advanceFixedTime} from './advance-fixed-time';
import {operateBaseHandlers} from './operate-base-handlers';
import {waitForAnimations} from './wait-for-animations';
import {readResource} from './read-resource';

const PROCESS_INSTANCE_KEY = '2251799813735874';
const PROCESS_DEFINITION_KEY = '2251799813735100';
const APPROVE_ORDER_INSTANCE_KEY = '2251799813735880';
const CHARGE_PAYMENT_INSTANCE_KEY = '2251799813735882';

const processInstance = createProcessInstance({
	processInstanceKey: PROCESS_INSTANCE_KEY,
	processDefinitionKey: PROCESS_DEFINITION_KEY,
	processDefinitionId: 'orderProcess',
	processDefinitionName: 'Order process',
	startDate: '2023-09-29T07:16:22.701+0000',
});

const elementInstance = (overrides: Parameters<typeof createElementInstance>[0]) =>
	createElementInstance({
		processInstanceKey: PROCESS_INSTANCE_KEY,
		processDefinitionKey: PROCESS_DEFINITION_KEY,
		processDefinitionId: 'orderProcess',
		...overrides,
	});

const chargePaymentInstance = elementInstance({
	elementInstanceKey: CHARGE_PAYMENT_INSTANCE_KEY,
	elementId: 'chargePayment',
	elementName: 'Charge payment',
	type: 'SERVICE_TASK',
	state: 'ACTIVE',
	startDate: '2023-09-29T07:16:22.740+0000',
	endDate: null,
});

const elementInstances = [
	elementInstance({
		elementInstanceKey: '2251799813735876',
		elementId: 'StartEvent_1',
		elementName: 'Order received',
		type: 'START_EVENT',
		state: 'COMPLETED',
		startDate: '2023-09-29T07:16:22.701+0000',
		endDate: '2023-09-29T07:16:22.730+0000',
	}),
	elementInstance({
		elementInstanceKey: '2251799813735878',
		elementId: 'Gateway_split',
		elementName: 'Fork',
		type: 'PARALLEL_GATEWAY',
		state: 'COMPLETED',
		startDate: '2023-09-29T07:16:22.730+0000',
		endDate: '2023-09-29T07:16:22.740+0000',
	}),
	elementInstance({
		elementInstanceKey: APPROVE_ORDER_INSTANCE_KEY,
		elementId: 'approveOrder',
		elementName: 'Approve order',
		type: 'USER_TASK',
		state: 'ACTIVE',
		startDate: '2023-09-29T07:16:22.740+0000',
		endDate: null,
	}),
	chargePaymentInstance,
];

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json(processInstance)}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(readResource('waitStateProcess.bpmn'))}),
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryElementInstancesResponse(elementInstances)),
		}),
		mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(chargePaymentInstance)}),
		mockGetProcessInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					createProcessDefinitionStatistic({elementId: 'StartEvent_1', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'Gateway_split', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'approveOrder', active: 1}),
					createProcessDefinitionStatistic({elementId: 'chargePayment', active: 1}),
				],
			}),
		}),
		mockGetProcessInstanceSequenceFlowsEndpoint({
			successResponse: HttpResponse.json({
				items: ['Flow_start', 'Flow_split_user', 'Flow_split_service'].map((elementId) => ({
					processInstanceKey: PROCESS_INSTANCE_KEY,
					elementId,
					tenantId: '<default>',
					processDefinitionId: 'orderProcess',
					processDefinitionKey: PROCESS_DEFINITION_KEY,
					sequenceFlowId: `${PROCESS_INSTANCE_KEY}_${elementId}`,
				})),
			}),
		}),
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createVariable({
							variableKey: `${PROCESS_INSTANCE_KEY}-orderId`,
							name: 'orderId',
							value: '"ORD-2023-0042"',
							processInstanceKey: PROCESS_INSTANCE_KEY,
							scopeKey: PROCESS_INSTANCE_KEY,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockQueryElementInstanceInspectionEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstanceInspectionResponse([
					createElementInstanceInspection({
						processInstanceKey: PROCESS_INSTANCE_KEY,
						elementInstanceKey: APPROVE_ORDER_INSTANCE_KEY,
						elementId: 'approveOrder',
						elementType: 'USER_TASK',
						bpmnProcessId: 'orderProcess',
						details: {waitStateType: 'USER_TASK', taskKey: '2251799813735900', dueDate: null},
					}),
					createElementInstanceInspection({
						processInstanceKey: PROCESS_INSTANCE_KEY,
						elementInstanceKey: CHARGE_PAYMENT_INSTANCE_KEY,
						elementId: 'chargePayment',
						elementType: 'SERVICE_TASK',
						bpmnProcessId: 'orderProcess',
						details: {
							waitStateType: 'JOB',
							jobKey: '2251799813735902',
							jobType: 'charge-payment',
							jobKind: 'BPMN_ELEMENT',
							listenerEventType: null,
							retries: 3,
						},
					}),
				]),
			),
		}),
		mockGetProcessInstanceWaitStateStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					{elementId: 'approveOrder', waitingCount: 1},
					{elementId: 'chargePayment', waitingCount: 1},
				],
			}),
		}),
	);
});

test.describe('view-wait-states', () => {
	test('operate-wait-states', async ({operatePreviewProcessInstancePage, page}) => {
		await operatePreviewProcessInstancePage.goto(
			PROCESS_INSTANCE_KEY,
			`/details?elementId=chargePayment&elementInstanceKey=${CHARGE_PAYMENT_INSTANCE_KEY}`,
		);
		await expect(operatePreviewProcessInstancePage.waitStateStatus('Waiting for job: charge-payment')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramElement('chargePayment')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessInstancePage.waitingOverlays.first()).toBeVisible();
		await expect(operatePreviewProcessInstancePage.waitingOverlays.last()).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'view-wait-states',
				fileName: 'operate-wait-states.png',
			}),
		});
	});
});
