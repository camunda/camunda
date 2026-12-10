/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {
	mockCurrentUserEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockLicenseEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryJobsEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryVariablesEndpoint,
	mockGetVariableEndpoint,
	mockGetElementInstanceEndpoint,
	mockGetDocumentEndpoint,
	mockResolveProcessInstanceIncidentsEndpoint,
	mockQueryAgentInstancesEndpoint,
	mockQueryAgentInstanceHistoryEndpoint,
	mockQueryUserTasksEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createIncident} from '#/shared-test-modules/api-mocks/incidents';
import {createAuditLog, createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createJob, createListenerJob, createQueryJobsResponse} from '#/shared-test-modules/api-mocks/jobs';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createQueryUserTasksResponse, createUserTask} from '#/shared-test-modules/api-mocks/user-tasks';
import {createQueryVariablesByUserTaskResponse, createVariable} from '#/shared-test-modules/api-mocks/variables';
import {createCallHierarchy} from '#/shared-test-modules/api-mocks/call-hierarchy';
import {
	createAgentInstance,
	createAgentInstanceHistoryItem,
	createQueryAgentInstanceHistoryResponse,
	createQueryAgentInstancesResponse,
} from '#/shared-test-modules/api-mocks/agent-instances';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';

const PROCESS_INSTANCE_ID = '2251799813685280';

test('should have no accessibility violations in the process instance diagram shell', async ({
	network,
	operatePreviewProcessInstancePage,
	makeAxeBuilder,
}) => {
	network.use(
		...processInstanceDiagramHandlers(),
		...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockGetProcessInstanceEndpoint({
			successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		}),
		mockGetProcessInstanceWaitStateStatisticsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
	await expect(operatePreviewProcessInstancePage.header).toBeVisible();
	await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Active: 1')).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test('should have no accessibility violations in the process instance diagram with a selected element', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
	makeAxeBuilder,
}) => {
	network.use(
		...processInstanceDiagramHandlers(),
		...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
	);

	await page.goto(`/operate/processes/${PROCESS_INSTANCE_ID}/variables?elementId=task-1`);
	await expect(operatePreviewProcessInstancePage.stateOverlay('Review invoice, Incidents: 1')).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test('should have no accessibility violations with the breadcrumb overflow menu open', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
	makeAxeBuilder,
}) => {
	const hierarchy = ['1', '2', '3', '4', '5', PROCESS_INSTANCE_ID].map((processInstanceKey) =>
		createCallHierarchy({processInstanceKey, processDefinitionName: `Process ${processInstanceKey}`}),
	);
	network.use(
		mockGetProcessInstanceCallHierarchyEndpoint({successResponse: HttpResponse.json(hierarchy)}),
		...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
	await page.getByRole('button', {name: 'More'}).click();
	await expect(page.getByRole('menuitem', {name: 'Process 3'})).toBeVisible();

	const results = await makeAxeBuilder().include('[role="menu"]').analyze();
	expect(results.violations).toEqual([]);
});

test.describe('Variables tab', () => {
	test.beforeEach(({network}) => {
		network.use(...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})));
		network.use(
			mockQueryVariablesEndpoint({
				successResponse: HttpResponse.json(
					createQueryVariablesByUserTaskResponse({
						items: [
							createVariable({name: 'amount', value: '100', variableKey: '1'}),
							createVariable({name: 'customer', value: '{"name": "Ada"}', variableKey: '2'}),
						],
					}),
				),
			}),
			mockGetVariableEndpoint({
				successResponse: HttpResponse.json(createVariable({name: 'amount', value: '100', variableKey: '1'})),
			}),
		);
	});

	test('should have no accessibility violations with variables listed', async ({
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await expect(operatePreviewProcessInstancePage.variableRow('amount')).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations while adding a variable', async ({
		operatePreviewProcessInstancePage,
		page,
		makeAxeBuilder,
		enableOperateDesignSystem,
	}) => {
		test.skip(
			!enableOperateDesignSystem,
			'The Carbon Monaco value editor fails color-contrast (placeholder and line content); main has the same Carbon code and scans only the DS variables tab',
		);
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await page.getByRole('button', {name: 'Add Variable'}).click();
		await expect(page.getByRole('textbox', {name: 'Name', exact: true})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations with the full value dialog open', async ({
		operatePreviewProcessInstancePage,
		page,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.variableRow('amount').getByRole('button', {name: 'Open'}).click();
		await expect(page.getByRole('dialog')).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

// The DS DataTable renders an unnamed expand column header. Remove once the DS names it: https://github.com/camunda/camunda/issues/64465#issuecomment-6927612096
const DS_EXPAND_COLUMN_HEADER_RULE = 'empty-table-header';

test.describe('Incidents tab', () => {
	test.beforeEach(({network}) => {
		network.use(
			...processInstanceHeaderHandlers(
				createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, hasIncident: true}),
			),
		);
		network.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident({errorMessage: 'Payment failed'})],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
	});

	test('should have no accessibility violations with incidents listed', async ({
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.incidentsTab.click();
		await expect(operatePreviewProcessInstancePage.incidentsTable).toBeVisible();

		const results = await makeAxeBuilder().disableRules([DS_EXPAND_COLUMN_HEADER_RULE]).analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations with an incident expanded', async ({
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.incidentsTab.click();
		await operatePreviewProcessInstancePage.expandIncidentRowButton.click();

		const results = await makeAxeBuilder().disableRules([DS_EXPAND_COLUMN_HEADER_RULE]).analyze();
		expect(results.violations).toEqual([]);
	});
});

test.describe('Listeners tab', () => {
	test.beforeEach(({network}) => {
		network.use(...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})));
	});

	test('should have no accessibility violations with listeners listed', async ({
		network,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		network.use(
			mockQueryJobsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createListenerJob({jobKey: '100', type: 'audit-listener'})],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.tab('Listeners').click();
		await expect(operatePreviewProcessInstancePage.listenersList).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

test.describe('Details tab', () => {
	test('should have no accessibility violations with the element instance details listed', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		const elementInstanceKey = '2251799813685281';
		network.use(
			...processInstanceDiagramHandlers(),
			...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		);
		network.use(
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate', 'tasklist']}})),
			}),
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({elementInstanceKey, elementId: 'task-1', type: 'USER_TASK'}),
				),
			}),
			mockQueryJobsEndpoint({
				successResponse: HttpResponse.json(createQueryJobsResponse([createJob({retries: 2, worker: 'email-worker'})])),
			}),
			mockQueryUserTasksEndpoint({
				successResponse: HttpResponse.json(
					createQueryUserTasksResponse({items: [createUserTask({assignee: 'demo', candidateGroups: ['sales']})]}),
				),
			}),
		);

		await page.goto(
			`/operate/processes/${PROCESS_INSTANCE_ID}/details?elementId=task-1&elementInstanceKey=${elementInstanceKey}`,
		);
		await expect(operatePreviewProcessInstancePage.elementInstanceDetailsList).toBeVisible();
		await expect(operatePreviewProcessInstancePage.elementInstanceDetailsList).toContainText('email-worker');
		await expect(page.getByRole('link', {name: 'Open Tasklist'})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations with AI agent details', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		const elementInstanceKey = '2251799813685281';
		network.use(
			...processInstanceDiagramHandlers(),
			...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		);
		network.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({elementInstanceKey, elementId: 'task-1', type: 'USER_TASK'}),
				),
			}),
			mockQueryAgentInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryAgentInstancesResponse([
						createAgentInstance({
							elementId: 'task-1',
							processInstanceKey: PROCESS_INSTANCE_ID,
							elementInstanceKeys: [elementInstanceKey],
						}),
					]),
				),
			}),
			mockQueryAgentInstanceHistoryEndpoint({
				successResponse: HttpResponse.json(
					createQueryAgentInstanceHistoryResponse([
						createAgentInstanceHistoryItem({
							role: 'ASSISTANT',
							content: [
								{contentType: 'TEXT', text: 'Latest AI assistant update'},
								{
									contentType: 'DOCUMENT',
									documentReference: createDocumentReference({metadata: {fileName: 'invoice.pdf'}}),
								},
							],
							toolCalls: [{toolCallId: 'call-1', toolName: 'searchFlights', elementId: null, arguments: {}}],
						}),
					]),
				),
			}),
		);

		await page.goto(
			`/operate/processes/${PROCESS_INSTANCE_ID}/details?elementId=task-1&elementInstanceKey=${elementInstanceKey}`,
		);
		await expect(operatePreviewProcessInstancePage.tabPanel).toBeVisible();
		await expect(page.getByRole('heading', {name: 'Agent Instance'})).toBeVisible();
		await expect(page.getByText('Latest AI assistant update')).toBeVisible();
		await expect(page.getByRole('heading', {name: 'Documents'})).toBeVisible();
		await expect(page.getByRole('heading', {name: 'Tool calls'})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

test.describe('Operations log tab', () => {
	test.beforeEach(({network}) => {
		network.use(...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})));
	});

	test('should have no accessibility violations with operations listed', async ({
		network,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		network.use(
			mockQueryAuditLogsEndpoint({
				successResponse: HttpResponse.json(createQueryAuditLogsResponse({items: [createAuditLog()]})),
			}),
		);
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.tab('Operations Log').click();
		await expect(operatePreviewProcessInstancePage.operationsLogTable).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

test.describe('Input mappings tab', () => {
	test('should have no accessibility violations with mappings listed', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		network.use(
			...processInstanceDiagramHandlers(),
			...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		);
		network.use(
			mockGetProcessDefinitionXmlEndpoint({
				successResponse: HttpResponse.text(
					BPMN_XML.replace(
						'<zeebe:userTask />',
						'<zeebe:userTask /><zeebe:ioMapping><zeebe:input source="=orderId" target="localOrderId" /></zeebe:ioMapping>',
					),
				),
			}),
		);
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID, '/input-mappings?elementId=task-1');
		await expect(page.getByRole('cell', {name: 'localOrderId'})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

test.describe('Output mappings tab', () => {
	test('should have no accessibility violations with mappings listed', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		network.use(
			...processInstanceDiagramHandlers(),
			...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		);
		network.use(
			mockGetProcessDefinitionXmlEndpoint({
				successResponse: HttpResponse.text(
					BPMN_XML.replace(
						'<zeebe:userTask />',
						'<zeebe:userTask /><zeebe:ioMapping><zeebe:output source="=result" target="processResult" /></zeebe:ioMapping>',
					),
				),
			}),
		);
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID, '/output-mappings?elementId=task-1');
		await expect(page.getByRole('cell', {name: 'processResult'})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

test('should have no accessibility violations in the instance history', async ({
	network,
	operatePreviewProcessInstancePage,
	makeAxeBuilder,
}) => {
	network.use(
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstancesResponse([
					createElementInstance({elementId: 'task-1', elementInstanceKey: '2251799813685290', elementName: 'Task 1'}),
				]),
			),
		}),
		...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
	await expect(operatePreviewProcessInstancePage.historyItem('Task 1')).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test.describe('Helper modal', () => {
	test.use({isProcessInstanceHelperHidden: false});

	test('should have no accessibility violations in the what moved helper modal', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		network.use(...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})));

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await expect(page.getByRole('dialog', {name: "Here's what moved in Operate"})).toBeVisible();

		const results = await makeAxeBuilder().include('[role="dialog"]').analyze();
		expect(results.violations).toEqual([]);
	});
});

const PNG_PIXEL = Buffer.from(
	'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=',
	'base64',
);

test('should have no accessibility violations in document variables and their dialogs', async ({
	network,
	page,
	operatePreviewProcessInstancePage,
	makeAxeBuilder,
}) => {
	network.use(
		...processInstanceHeaderHandlers(createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})),
		...processInstanceDiagramHandlers(),
	);
	network.use(
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [
						createVariable({
							name: 'attachments',
							variableKey: '1',
							value: JSON.stringify([
								createDocumentReference({
									documentId: 'doc-1',
									metadata: {fileName: 'first.png', contentType: 'image/png'},
								}),
								createDocumentReference({
									documentId: 'doc-2',
									metadata: {fileName: 'second.pdf', expiresAt: '2000-01-01T00:00:00.000Z'},
								}),
							]),
						}),
						createVariable({
							name: 'contract',
							variableKey: '2',
							value: JSON.stringify(
								createDocumentReference({
									documentId: 'doc-3',
									metadata: {fileName: 'contract.pdf', contentType: 'application/pdf'},
								}),
							),
						}),
					],
				}),
			),
		}),
		mockGetDocumentEndpoint({
			successResponse: new HttpResponse(PNG_PIXEL, {headers: {'Content-Type': 'image/png'}}),
		}),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID, '/variables');
	await expect(
		operatePreviewProcessInstancePage.variableRow('contract').getByRole('link', {name: 'Download'}),
	).toBeVisible();

	const variablesResults = await makeAxeBuilder().analyze();
	expect(variablesResults.violations).toEqual([]);

	await operatePreviewProcessInstancePage
		.variableRow('attachments')
		.getByRole('button', {name: 'View documents'})
		.click();
	const list = page.getByRole('dialog', {name: '2 documents in attachments'});
	await expect(list.getByRole('listitem', {name: 'second.pdf'})).toBeVisible();

	const listResults = await makeAxeBuilder().include('[role="dialog"]').analyze();
	expect(listResults.violations).toEqual([]);

	await list.getByRole('listitem', {name: 'first.png'}).getByRole('button', {name: 'Preview'}).click();
	const preview = page.getByRole('dialog', {name: 'Preview: first.png'});
	await expect(preview.getByRole('img', {name: 'first.png'})).toBeVisible();

	const previewResults = await makeAxeBuilder().include('[role="dialog"]').analyze();
	expect(previewResults.violations).toEqual([]);
});

test.describe('Header operations', () => {
	test.beforeEach(({network}) => {
		network.use(
			...processInstanceHeaderHandlers(
				createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, tenantId: 'tenant-a', hasIncident: true}),
			),
			...processInstanceDiagramHandlers(),
		);
	});

	test('should have no accessibility violations with the expanded header actions and cancel confirmation', async ({
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await expect(page.getByRole('button', {name: `Retry instance ${PROCESS_INSTANCE_ID}`})).toBeEnabled();

		const actionsResults = await makeAxeBuilder().analyze();
		expect(actionsResults.violations).toEqual([]);

		await page.getByRole('button', {name: `Cancel instance ${PROCESS_INSTANCE_ID}`}).click();
		await expect(
			operatePreviewProcessInstancePage.confirmationDialog().getByRole('button', {name: 'Apply'}),
		).toBeEnabled();

		const confirmationResults = await makeAxeBuilder().analyze();
		expect(confirmationResults.violations).toEqual([]);
	});

	test('should have no accessibility violations with the collapsed header actions and cancel confirmation', async ({
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		await page.setViewportSize({width: 1024, height: 768});

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await operatePreviewProcessInstancePage.actionsButton.click();
		await expect(operatePreviewProcessInstancePage.menuItem('Suspend')).toBeEnabled();

		const menuResults = await makeAxeBuilder().include('[role="menu"]').analyze();
		expect(menuResults.violations).toEqual([]);

		await operatePreviewProcessInstancePage.menuItem('Cancel').click();
		await expect(
			operatePreviewProcessInstancePage.confirmationDialog().getByRole('button', {name: 'Apply'}),
		).toBeEnabled();

		const confirmationResults = await makeAxeBuilder().analyze();
		expect(confirmationResults.violations).toEqual([]);
	});

	test('should have no accessibility violations with a failed header operation status', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
		makeAxeBuilder,
	}) => {
		network.use(
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: new HttpResponse(null, {status: 500}),
			}),
		);

		await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_ID);
		await page.getByRole('button', {name: `Retry instance ${PROCESS_INSTANCE_ID}`}).click();
		await expect(operatePreviewProcessInstancePage.headerOperationFailureStatus).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});
