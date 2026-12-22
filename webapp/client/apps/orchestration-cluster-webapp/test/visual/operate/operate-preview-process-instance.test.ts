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
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockQueryAgentInstancesEndpoint,
	mockQueryAgentInstanceHistoryEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryElementInstanceIncidentsEndpoint,
	mockQueryJobsEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {createAuditLog, createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {createJob, createListenerJob, createQueryJobsResponse} from '#/shared-test-modules/api-mocks/jobs';
import {
	createAgentInstance,
	createAgentInstanceHistoryItem,
	createQueryAgentInstanceHistoryResponse,
} from '#/shared-test-modules/api-mocks/agent-instances';
import {createIncident} from '#/shared-test-modules/api-mocks/incidents';
import {createDocumentContent} from '#/shared-test-modules/api-mocks/documents';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createQueryVariablesByUserTaskResponse, createVariable} from '#/shared-test-modules/api-mocks/variables';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';

const PROCESS_INSTANCE_ID = '2251799813685280';

const HISTORY_ITEMS = [
	createElementInstance({
		elementId: 'start',
		elementInstanceKey: '2251799813685281',
		elementName: 'Start',
		type: 'START_EVENT',
		state: 'COMPLETED',
	}),
	createElementInstance({
		elementId: 'task-1',
		elementInstanceKey: '2251799813685290',
		elementName: 'Task 1',
		type: 'SERVICE_TASK',
		state: 'ACTIVE',
	}),
];

test.beforeEach(({network}) => {
	network.use(
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryElementInstancesResponse(HISTORY_ITEMS)),
		}),
		...processInstanceDiagramHandlers(),
		...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
	);
});

test('should match the process instance diagram panel snapshot with state overlays', async ({
	operatePreviewProcessInstancePage,
}) => {
	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);

	await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Active: 1')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.diagramPanel).toHaveScreenshot();
});

test('should match the process instance diagram panel snapshot with a selected element', async ({
	operatePreviewProcessInstancePage,
	page,
}) => {
	await page.goto(`/operate-preview/processes/${PROCESS_INSTANCE_ID}/variables?elementId=task-1`);

	await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Active: 1')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.diagramPanel).toHaveScreenshot();
});

test(
	'should match the process instance diagram panel snapshot with a keyboard-focused element',
	{tag: '@desktop'},
	async ({operatePreviewProcessInstancePage}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);

		await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Active: 1')).toBeVisible();
		await operatePreviewProcessInstancePage.diagramElement('task-1').focus();

		await expect(operatePreviewProcessInstancePage.diagramElement('task-1')).toBeFocused();
		await expect(
			operatePreviewProcessInstancePage.diagramPanel.getByText(
				'Use the arrow keys to move between elements and Enter to select.',
			),
		).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramPanel).toHaveScreenshot();
	},
);

test(
	'should match the process instance diagram panel snapshot with a keyboard-focused selected element',
	{tag: '@desktop'},
	async ({operatePreviewProcessInstancePage, page}) => {
		await page.goto(`/operate-preview/processes/${PROCESS_INSTANCE_ID}/variables?elementId=task-1`);

		await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Active: 1')).toBeVisible();
		await operatePreviewProcessInstancePage.diagramElement('task-1').focus();

		await expect(operatePreviewProcessInstancePage.diagramElement('task-1')).toBeFocused();
		await expect(
			operatePreviewProcessInstancePage.diagramPanel.getByText(
				'Use the arrow keys to move between elements and Enter to select.',
			),
		).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramPanel).toHaveScreenshot();
	},
);

test(
	'should match the process instance diagram panel snapshot with an active agent',
	{tag: '@desktop'},
	async ({network, operatePreviewProcessInstancePage, page}) => {
		network.use(
			mockQueryAgentInstancesEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createAgentInstance({elementId: 'task-1', processInstanceKey: PROCESS_INSTANCE_ID})],
					}),
				),
			}),
		);
		await page.emulateMedia({reducedMotion: 'reduce'});
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);

		await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Active: 1')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramPanel.getByText('Thinking...')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.diagramPanel).toHaveScreenshot();
	},
);

test('should match the process instance variables tab snapshot', async ({
	network,
	operatePreviewProcessInstancePage,
}) => {
	network.use(
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(
				createQueryVariablesByUserTaskResponse({
					items: [
						createVariable({name: 'amount', value: '100', variableKey: '1'}),
						createVariable({name: 'customer', value: '{"name":"Jane","address":{"city":"Berlin"}}', variableKey: '2'}),
					],
				}),
			),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);

	await expect(operatePreviewProcessInstancePage.variableRow('customer')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.variablesList).toHaveScreenshot();
});

test.describe('incidents tab', () => {
	const LONG_ERROR_MESSAGE =
		"Expected result of the expression '=orderTotal * (1 + taxRate)' to be 'NUMBER', but was 'STRING'. The evaluation reported: failed to evaluate expression 'orderTotal * (1 + taxRate)': no variable found for name 'taxRate' while resolving the tax for the order.";
	const LONG_ELEMENT_ID = 'calculate-order-total-including-regional-taxes-and-shipping';
	const incident = createIncident({
		errorType: 'EXTRACT_VALUE_ERROR',
		errorMessage: LONG_ERROR_MESSAGE,
		elementId: LONG_ELEMENT_ID,
	});

	test.beforeEach(async ({network, operatePreviewProcessInstancePage}) => {
		const incidents = HttpResponse.json(
			createPaginatedResponse({
				items: [
					incident,
					createIncident({
						incidentKey: '2251799813685292',
						elementInstanceKey: '2251799813685293',
						elementId: 'task-2',
						errorMessage: 'No more retries left.',
					}),
				],
				page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
			}),
		);
		network.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, hasIncident: true}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidents}),
			mockQueryElementInstanceIncidentsEndpoint({successResponse: incidents}),
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({
						elementInstanceKey: incident.elementInstanceKey,
						elementId: incident.elementId,
						processInstanceKey: PROCESS_INSTANCE_ID,
					}),
				),
			}),
		);

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.incidentsTab.click();
		await expect(operatePreviewProcessInstancePage.incidentsTable.getByRole('row')).toHaveCount(3);
	});

	test('should match the incidents tab snapshot with a selected row', async ({operatePreviewProcessInstancePage}) => {
		const row = operatePreviewProcessInstancePage.incidentsTable.getByRole('row').filter({hasText: 'Expected result'});

		await row.click();

		await expect(row).toContainText('Selected');
		await expect(operatePreviewProcessInstancePage.incidentsList).toHaveScreenshot();
	});

	test('should match the incidents tab snapshot with an expanded row', async ({operatePreviewProcessInstancePage}) => {
		const row = operatePreviewProcessInstancePage.incidentsTable.getByRole('row').filter({hasText: 'Expected result'});

		await row.getByRole('button', {name: 'Expand row'}).click();

		await expect(operatePreviewProcessInstancePage.incidentsTable.getByText('Job ID')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.incidentsList).toHaveScreenshot();
	});
});

test.describe('incidents tab with several incidents', () => {
	const ERROR_TYPES = ['JOB_NO_RETRIES', 'EXTRACT_VALUE_ERROR', 'IO_MAPPING_ERROR'] as const;
	const incidents = [
		'Payment failed',
		'Invoice rejected',
		'Address missing',
		'Stock unavailable',
		'Credit declined',
	].map((errorMessage, index) =>
		createIncident({
			incidentKey: `22517998136853${index}0`,
			elementInstanceKey: `22517998136853${index}1`,
			errorType: ERROR_TYPES[index % ERROR_TYPES.length],
			errorMessage,
			creationTime: `2026-01-15T10:0${index}:00.000Z`,
		}),
	);

	test.beforeEach(async ({network, operatePreviewProcessInstancePage}) => {
		const response = HttpResponse.json(
			createPaginatedResponse({
				items: incidents,
				page: {totalItems: incidents.length, startCursor: null, endCursor: null, hasMoreTotalItems: false},
			}),
		);
		network.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, hasIncident: true}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: response}),
			mockQueryElementInstanceIncidentsEndpoint({successResponse: response}),
		);

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.incidentsTab.click();
		await expect(operatePreviewProcessInstancePage.incidentsTable.getByRole('row')).toHaveCount(incidents.length + 1);
	});

	test('should match the incidents tab snapshot with several rows', async ({operatePreviewProcessInstancePage}) => {
		await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
	});

	test('should match the incidents tab snapshot with a hovered row', async ({operatePreviewProcessInstancePage}) => {
		await operatePreviewProcessInstancePage.incidentsTable
			.getByRole('row')
			.filter({hasText: 'Invoice rejected'})
			.getByRole('cell')
			.last()
			.hover({position: {x: 4, y: 4}});

		await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
	});
});

test('should match the process instance listeners tab snapshot', async ({
	network,
	operatePreviewProcessInstancePage,
}) => {
	network.use(
		mockQueryJobsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createListenerJob({jobKey: '100', type: 'audit-listener'}),
						createListenerJob({jobKey: '101', type: 'notify-listener', state: 'FAILED'}),
					],
					page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
	await operatePreviewProcessInstancePage.tab('Listeners').click();

	await expect(operatePreviewProcessInstancePage.listenersList.getByText('audit-listener')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
});

test('should match the process instance details tab snapshot', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
}) => {
	const elementInstanceKey = '2251799813685290';
	network.use(
		mockGetElementInstanceEndpoint({
			successResponse: HttpResponse.json(
				createElementInstance({
					elementId: 'task-1',
					elementInstanceKey,
					type: 'USER_TASK',
					state: 'COMPLETED',
					startDate: '2026-01-15T10:00:00.000Z',
					endDate: '2026-01-15T10:00:30.000Z',
				}),
			),
		}),
		mockQueryJobsEndpoint({
			successResponse: HttpResponse.json(
				createQueryJobsResponse([createJob({retries: 2, priority: 7, type: 'send-email', worker: 'email-worker'})]),
			),
		}),
	);

	await page.goto(
		`/operate-preview/processes/${PROCESS_INSTANCE_ID}/details?elementId=task-1&elementInstanceKey=${elementInstanceKey}`,
	);

	await expect(operatePreviewProcessInstancePage.elementInstanceDetailsList.getByText('email-worker')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
});

test('should match the process instance details tab snapshot with AI agent details', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
}) => {
	const elementInstanceKey = '2251799813685290';
	network.use(
		mockGetElementInstanceEndpoint({
			successResponse: HttpResponse.json(
				createElementInstance({
					elementId: 'task-1',
					elementInstanceKey,
					type: 'USER_TASK',
					state: 'ACTIVE',
				}),
			),
		}),
		mockQueryAgentInstancesEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createAgentInstance({
							elementId: 'task-1',
							processInstanceKey: PROCESS_INSTANCE_ID,
							elementInstanceKeys: [elementInstanceKey],
							metrics: {
								inputTokens: 120,
								outputTokens: 80,
								reasoningTokenCount: 10,
								cacheCreationTokenCount: 0,
								cacheReadTokenCount: 0,
								modelCalls: 3,
								toolCalls: 2,
							},
							limits: {maxModelCalls: 5, maxToolCalls: 4, maxTokens: 500},
						}),
					],
				}),
			),
		}),
		mockQueryAgentInstanceHistoryEndpoint({
			successResponse: HttpResponse.json(
				createQueryAgentInstanceHistoryResponse([
					createAgentInstanceHistoryItem({
						role: 'ASSISTANT',
						content: [
							{contentType: 'TEXT', text: 'I found two possible options.'},
							createDocumentContent({metadata: {fileName: 'itinerary.pdf', size: 24576}}),
							createDocumentContent({
								delivery: 'REFERENCE',
								handle: {type: 'drive', id: 'file-1'},
								metadata: {fileName: 'travel-policy.pdf', size: 1048576, expiresAt: '2000-01-01T00:00:00.000Z'},
							}),
						],
					}),
				]),
			),
		}),
	);

	await page.goto(
		`/operate-preview/processes/${PROCESS_INSTANCE_ID}/details?elementId=task-1&elementInstanceKey=${elementInstanceKey}`,
	);

	await expect(page.getByRole('heading', {name: 'Agent Instance'})).toBeVisible();
	await expect(page.getByText('I found two possible options.')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
});

test('should match the process instance operations log tab snapshot', async ({
	network,
	operatePreviewProcessInstancePage,
}) => {
	network.use(
		mockQueryAuditLogsEndpoint({
			successResponse: HttpResponse.json(createQueryAuditLogsResponse({items: [createAuditLog()]})),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
	await operatePreviewProcessInstancePage.tab('Operations Log').click();

	await expect(operatePreviewProcessInstancePage.operationsLogTable.getByRole('cell', {name: 'Create'})).toBeVisible();
	await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
});

test.describe('operations log tab with several operations', () => {
	test.beforeEach(async ({network, operatePreviewProcessInstancePage}) => {
		network.use(
			mockQueryAuditLogsEndpoint({
				successResponse: HttpResponse.json(
					createQueryAuditLogsResponse({
						items: [
							createAuditLog({auditLogKey: '1', operationType: 'CREATE', entityType: 'PROCESS_INSTANCE'}),
							createAuditLog({auditLogKey: '2', operationType: 'MODIFY', entityType: 'PROCESS_INSTANCE'}),
							createAuditLog({auditLogKey: '3', operationType: 'RESOLVE', entityType: 'INCIDENT'}),
							createAuditLog({auditLogKey: '4', operationType: 'UPDATE', entityType: 'VARIABLE'}),
							createAuditLog({auditLogKey: '5', operationType: 'CANCEL', entityType: 'PROCESS_INSTANCE'}),
						],
					}),
				),
			}),
		);

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.tab('Operations Log').click();
		await expect(operatePreviewProcessInstancePage.operationsLogTable.getByRole('row')).toHaveCount(6);
	});

	test('should match the operations log tab snapshot with several rows', async ({
		operatePreviewProcessInstancePage,
	}) => {
		await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
	});

	test('should match the operations log tab snapshot with a hovered row', async ({
		operatePreviewProcessInstancePage,
	}) => {
		await operatePreviewProcessInstancePage.operationsLogTable
			.getByRole('row')
			.filter({hasText: 'Resolve'})
			.getByRole('cell')
			.last()
			.hover({position: {x: 4, y: 4}});

		await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
	});
});

test('should match the process instance input mappings tab snapshot', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
}) => {
	network.use(
		mockGetProcessDefinitionXmlEndpoint({
			successResponse: HttpResponse.text(
				BPMN_XML.replace(
					'<zeebe:userTask />',
					'<zeebe:userTask /><zeebe:ioMapping><zeebe:input source="=orderId" target="localOrderId" /><zeebe:input source="=amount * 2" target="doubledAmount" /></zeebe:ioMapping>',
				),
			),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID, '/input-mappings?elementId=task-1');

	await expect(page.getByRole('cell', {name: 'localOrderId'})).toBeVisible();
	await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
});

test(
	'should match the instance history panel snapshot',
	{tag: '@desktop'},
	async ({operatePreviewProcessInstancePage}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);

		await expect(operatePreviewProcessInstancePage.historyItem('Task 1')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.historyPanel).toHaveScreenshot();
	},
);

test(
	'should match the filtered instance history panel snapshot',
	{tag: '@desktop'},
	async ({operatePreviewProcessInstancePage, page}) => {
		await page.goto(`/operate-preview/processes/${PROCESS_INSTANCE_ID}/variables?elementSearch=Task`);

		await expect(operatePreviewProcessInstancePage.searchResultItem('Task 1')).toBeVisible();
		await expect(operatePreviewProcessInstancePage.historyPanel).toHaveScreenshot();
	},
);

test('should match the mobile instance history tab snapshot', async ({page}) => {
	await page.setViewportSize({width: 800, height: 900});
	await page.goto(`/operate-preview/processes/${PROCESS_INSTANCE_ID}/history`);

	await expect(
		page.getByRole('tree', {name: 'Instance History'}).getByRole('treeitem', {name: 'Task 1'}),
	).toBeVisible();
	await expect(page.getByRole('main')).toHaveScreenshot();
});

test('should match the process instance output mappings tab snapshot', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
}) => {
	network.use(
		mockGetProcessDefinitionXmlEndpoint({
			successResponse: HttpResponse.text(
				BPMN_XML.replace(
					'<zeebe:userTask />',
					'<zeebe:userTask /><zeebe:ioMapping><zeebe:output source="=result" target="processResult" /><zeebe:output source="=total * 2" target="doubledTotal" /></zeebe:ioMapping>',
				),
			),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID, '/output-mappings?elementId=task-1');

	await expect(page.getByRole('cell', {name: 'processResult'})).toBeVisible();
	await expect(operatePreviewProcessInstancePage.tabPanel).toHaveScreenshot();
});

test.describe('helper modal', () => {
	test.use({isProcessInstanceHelperHidden: false});

	test(
		'should match the what moved helper modal snapshot',
		{tag: '@desktop'},
		async ({page, operatePreviewProcessInstancePage}) => {
			await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);

			const helper = page.getByRole('dialog', {name: "Here's what moved in Operate"});
			await expect(helper).toBeVisible();
			await expect(
				helper.getByRole('img', {name: 'Process instance details page with incidents tab and diagram'}),
			).toHaveJSProperty('complete', true);
			await expect(helper).toHaveScreenshot();
		},
	);
});
