/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Process instance modification" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/process-instance-modification/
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
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {advanceFixedTime} from './advance-fixed-time';
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {waitForAnimations} from './wait-for-animations';

const PROCESS_INSTANCE_KEY = '2251799813888430';
const PROCESS_DEFINITION_KEY = '2251799813687567';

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
		processDefinitionId: 'eventBasedGatewayProcess',
		elementId,
		elementName,
		type,
		state,
		hasIncident: state === 'ACTIVE',
		startDate,
		endDate,
	});

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		mockGetProcessInstanceEndpoint({
			successResponse: HttpResponse.json(
				createProcessInstance({
					processInstanceKey: PROCESS_INSTANCE_KEY,
					processDefinitionKey: PROCESS_DEFINITION_KEY,
					processDefinitionId: 'eventBasedGatewayProcess',
					processDefinitionName: 'Event based gateway with timer start',
					processDefinitionVersion: 2,
					startDate: '2023-09-29T12:36:31.762+0000',
					hasIncident: true,
				}),
			),
		}),
		mockGetProcessDefinitionXmlEndpoint({
			successResponse: HttpResponse.text(readResource('eventBasedGatewayProcess.bpmn')),
		}),
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstancesResponse([
					elementInstance(
						'2251799813888432',
						'timerStartEvent',
						'Every 10 second',
						'START_EVENT',
						'COMPLETED',
						'2023-09-29T12:36:31.762+0000',
						'2023-09-29T12:36:31.762+0000',
					),
					elementInstance(
						'2251799813888434',
						'eventBasedGateway',
						'eventBasedGateway',
						'EVENT_BASED_GATEWAY',
						'COMPLETED',
						'2023-09-29T12:36:31.762+0000',
						'2023-09-29T12:37:31.772+0000',
					),
					elementInstance(
						'2251799813901249',
						'timerEvent',
						'1 minute',
						'INTERMEDIATE_CATCH_EVENT',
						'COMPLETED',
						'2023-09-29T12:37:31.772+0000',
						'2023-09-29T12:37:31.772+0000',
					),
					elementInstance(
						'2251799813901251',
						'messageTask',
						'Message task',
						'SERVICE_TASK',
						'ACTIVE',
						'2023-09-29T12:37:31.772+0000',
						null,
					),
				]),
			),
		}),
		mockGetProcessInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					createProcessDefinitionStatistic({elementId: 'eventBasedGateway', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'messageTask', incidents: 1}),
					createProcessDefinitionStatistic({elementId: 'timerEvent', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'timerStartEvent', completed: 1}),
				],
			}),
		}),
		mockGetProcessInstanceSequenceFlowsEndpoint({
			successResponse: HttpResponse.json({
				items: ['SequenceFlow_027co6p', 'SequenceFlow_17b7oxn', 'SequenceFlow_0lplwad'].map((elementId) => ({
					processInstanceKey: PROCESS_INSTANCE_KEY,
					elementId,
					tenantId: '<default>',
					processDefinitionId: 'eventBasedGatewayProcess',
					processDefinitionKey: PROCESS_DEFINITION_KEY,
					sequenceFlowId: '',
				})),
			}),
		}),
		mockQueryProcessInstanceIncidentsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createIncident({
							incidentKey: '2251799813901253',
							processDefinitionId: 'eventBasedGatewayProcess',
							processDefinitionKey: PROCESS_DEFINITION_KEY,
							processInstanceKey: PROCESS_INSTANCE_KEY,
							errorMessage: "failed to evaluate expression 'clientId': no variable found for name 'clientId'",
							errorType: 'EXTRACT_VALUE_ERROR',
							elementId: 'messageTask',
							elementInstanceKey: '2251799813901251',
							creationTime: '2023-09-29T12:37:31.772+0000',
							jobKey: null,
						}),
					],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
		mockQueryVariablesEndpoint({successResponse: HttpResponse.json(createPaginatedResponse())}),
	);
});

test.describe('process-instance-modification', () => {
	test('process-instance-modification', async ({operatePreviewProcessInstancePage, page}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_KEY);
		await expect(operatePreviewProcessInstancePage.diagramElement('messageTask')).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessInstancePage.stateOverlay('Incidents: 1')).toBeVisible();
		await operatePreviewProcessInstancePage.action('Modify', PROCESS_INSTANCE_KEY).click();
		await operatePreviewProcessInstancePage.modificationModeContinueButton.click();
		await expect(operatePreviewProcessInstancePage.reviewModificationsButton).toBeVisible();
		await advanceFixedTime(page, 1000);
		await expect(operatePreviewProcessInstancePage.stateOverlay('Incidents: 1')).toBeVisible();

		await waitForAnimations(page);
		await page.screenshot({
			path: getScreenshotPath({
				baseUrl: import.meta.url,
				folder: 'process-instance-modification',
				fileName: 'process-instance-modification.png',
			}),
		});
	});
});
