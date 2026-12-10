/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import type {ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockCurrentUserEndpoint,
	mockGetBatchOperationEndpoint,
	mockGetProcessDefinitionEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockResumeProcessDefinitionsEndpoint,
	mockSuspendProcessDefinitionsEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {createBatchOperation} from '#/shared-test-modules/api-mocks/batch-operations';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createQueryDecisionDefinitionsResponse} from '#/shared-test-modules/api-mocks/decision-definitions';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import type {Page} from '@playwright/test';
import type {OperatePreviewProcessesPage} from '#/pages/operate/OperatePreviewProcesses.page';
import {batchMoveScenarioHandlers, defaultOperatePreviewProcessesHandlers} from './operate-preview-processes.handlers';

type PlanBatchMoveArgs = {
	page: Page;
	operatePreviewProcessesPage: OperatePreviewProcessesPage;
};

async function planBatchMove({page, operatePreviewProcessesPage}: PlanBatchMoveArgs) {
	await operatePreviewProcessesPage.selectInstance('1');
	await page.getByRole('button', {name: 'Move'}).click();
	await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();
	await page.locator('[data-element-id="end_event"]').click();
	await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();
	await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
}

const BPMN_XML = `<?xml version="1.0" encoding="UTF-8"?>
<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" id="d" targetNamespace="http://bpmn.io/schema/bpmn">
  <bpmn:process id="order" isExecutable="true">
    <bpmn:startEvent id="start" name="Start" />
  </bpmn:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_1">
    <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="order">
      <bpmndi:BPMNShape id="start_di" bpmnElement="start">
        <dc:Bounds x="152" y="82" width="36" height="36" />
      </bpmndi:BPMNShape>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn:definitions>`;

function mockOrderVersions(items: ProcessDefinition[]) {
	return mockQueryProcessDefinitionsEndpoint({
		schema: z.object({filter: z.object({processDefinitionId: z.object({$eq: z.literal('order')})})}),
		successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
		failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
	});
}

function mockSuspendedAndDeletedVersions() {
	const suspended = createProcessDefinition({
		processDefinitionId: 'order',
		name: 'Order process',
		processDefinitionKey: '2251799813685279',
		version: 3,
		state: 'SUSPENDED',
	});
	return mockOrderVersions([
		suspended,
		{...suspended, processDefinitionKey: '2251799813685222', version: 2, state: 'ACTIVE'},
		{...suspended, processDefinitionKey: '2251799813685111', version: 1, state: 'DELETED'},
	]);
}

test.use({handlers: [defaultOperatePreviewProcessesHandlers, {scope: 'test'}]});

test.describe('Operate Processes DS preview (/operate/processes)', () => {
	test('should keep the tenant, instance, and element filters of a legacy process list bookmark', async ({page}) => {
		await page.goto('/operate/processes?active=true&tenant=tenant-a&ids=2251799813685249&flowNodeId=start');

		await expect(page).toHaveURL(/\/operate\/processes\?/);
		const {searchParams} = new URL(page.url());
		expect(searchParams.get('tenantId')).toBe('tenant-a');
		expect(searchParams.get('processInstanceKey')).toBe(JSON.stringify('2251799813685249'));
		expect(searchParams.get('elementId')).toBe('start');
		expect(searchParams.get('flowNodeId')).toBeNull();
		expect(searchParams.get('tenant')).toBeNull();
		expect(searchParams.get('ids')).toBeNull();
	});

	test('should render the filters and the process instances table', async ({operatePreviewProcessesPage}) => {
		await operatePreviewProcessesPage.goto('?active=true');

		await expect(operatePreviewProcessesPage.heading).toBeAttached();
		await expect(operatePreviewProcessesPage.nameFilter).toBeVisible();
		await expect(operatePreviewProcessesPage.noProcessSelected).toBeVisible();
		await expect(operatePreviewProcessesPage.instancesTable).toBeVisible();
		await expect(operatePreviewProcessesPage.instancesTable.getByText('Order process')).toBeVisible();
	});

	test('should render the diagram panel header and diagram for a selected process version', async ({
		network,
		operatePreviewProcessesPage,
	}) => {
		network.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({processDefinitionId: 'order', name: 'Order process', version: 1})],
					}),
				),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operatePreviewProcessesPage.goto('?active=true&process=order&version=1');

		const panel = operatePreviewProcessesPage.diagramPanel;
		await expect(operatePreviewProcessesPage.diagramProcessName('Order process')).toBeVisible();
		await expect(operatePreviewProcessesPage.processIdLabel).toBeVisible();
		await expect(panel.getByRole('region', {name: 'Diagram', exact: true})).toBeVisible();
		await expect(operatePreviewProcessesPage.noProcessSelected).toBeHidden();
	});

	test('should download the BPMN XML with the selected process name and version', async ({
		network,
		operatePreviewProcessesPage,
		page,
	}) => {
		network.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({processDefinitionId: 'order', name: 'Order process', version: 1})],
					}),
				),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operatePreviewProcessesPage.goto('?active=true&process=order&version=1');

		const downloadEvent = page.waitForEvent('download');
		await operatePreviewProcessesPage.diagramPanel.getByRole('button', {name: 'Download XML'}).click();
		const download = await downloadEvent;

		expect(download.suggestedFilename()).toBe('order-process_v1.bpmn');
		expect(await download.failure()).toBeNull();
	});

	test('should show an error state in the table when the search fails and recover on try again', async ({
		network,
		operatePreviewProcessesPage,
		enableOperateDesignSystem,
	}) => {
		test.skip(
			!enableOperateDesignSystem,
			'Carbon table error state only asks to refresh the page; it has no Try again control',
		);
		network.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: new HttpResponse(null, {status: 500}),
			}),
		);
		await operatePreviewProcessesPage.goto('?active=true');
		await expect(operatePreviewProcessesPage.instancesTable.getByText("Couldn't fetch data")).toBeVisible({
			timeout: 15000,
		});

		network.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({processInstanceKey: '2251799813685249', processDefinitionName: 'Order process'}),
						],
					}),
				),
			}),
		);
		await operatePreviewProcessesPage.instancesTable.getByRole('button', {name: 'Try again'}).click();

		await expect(operatePreviewProcessesPage.instancesTable.getByText('Order process')).toBeVisible();
	});

	test('should show a permission state in the table when the search is forbidden', async ({
		network,
		operatePreviewProcessesPage,
		enableOperateDesignSystem,
	}) => {
		test.skip(
			!enableOperateDesignSystem,
			'Carbon table shows the generic fetch error for a forbidden search; the permission state is DS-only',
		);
		network.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json({}, {status: 403}),
			}),
		);
		await operatePreviewProcessesPage.goto('?active=true');

		await expect(operatePreviewProcessesPage.instancesTable.getByText('You need permission')).toBeVisible({
			timeout: 15000,
		});
		await expect(operatePreviewProcessesPage.instancesTable.getByRole('button', {name: 'Try again'})).toBeVisible();
	});

	test('should filter the process instances by the inline variable condition', async ({
		network,
		operatePreviewProcessesPage,
		page,
	}) => {
		await operatePreviewProcessesPage.goto('?active=true');
		await expect(operatePreviewProcessesPage.instancesTable.getByText('Order process')).toBeVisible();
		network.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({
					filter: z.object({
						variables: z.tuple([
							z.strictObject({name: z.literal('status'), value: z.strictObject({$eq: z.literal('"open"')})}),
						]),
					}),
				}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({
								processInstanceKey: '2251799813685250',
								processDefinitionName: 'Filtered process',
							}),
						],
					}),
				),
				failureResponse: HttpResponse.json({}, {status: 400}),
			}),
		);

		await page.getByRole('button', {name: 'More filters'}).click();
		await page.getByRole('menuitem', {name: 'Variables'}).click();
		await operatePreviewProcessesPage.variableNameInput.fill('status');
		await operatePreviewProcessesPage.variableValueInput.fill('"open"');

		await expect(operatePreviewProcessesPage.instancesTable.getByText('Filtered process')).toBeVisible();
	});

	test('should offer the variables modal instead of the inline fields for several conditions', async ({
		operatePreviewProcessesPage,
		page,
	}) => {
		await operatePreviewProcessesPage.goto('?active=true');

		await page.getByRole('button', {name: 'More filters'}).click();
		await page.getByRole('menuitem', {name: 'Variables'}).click();
		await page.getByRole('button', {name: 'Add condition'}).click();
		const dialog = page.getByRole('dialog', {name: 'Filter by variable'});
		await dialog.getByRole('textbox', {name: 'Name', exact: true}).fill('status');
		await dialog.getByRole('textbox', {name: 'Value', exact: true}).fill('"open"');
		await dialog.getByRole('button', {name: 'Add condition'}).click();
		await dialog.getByRole('textbox', {name: 'Name', exact: true}).last().fill('retries');
		await dialog.getByRole('combobox', {name: 'Operator'}).last().click();
		await page.getByRole('option', {name: 'exists', exact: true}).click();
		await dialog.getByRole('button', {name: 'Apply'}).click();

		await expect(
			page.getByRole('list', {name: 'Active variable filters'}).getByText('status equals "open"'),
		).toBeVisible();
		await expect(page.getByRole('button', {name: 'Edit conditions'})).toBeVisible();
		await expect(page.getByRole('textbox', {name: 'Name', exact: true})).toBeHidden();
	});

	test('should resume a suspended version and show it as active once Operate reports it', async ({
		network,
		operatePreviewProcessesPage,
	}) => {
		const suspended = createProcessDefinition({
			processDefinitionId: 'order',
			name: 'Order process',
			processDefinitionKey: '2251799813685279',
			version: 1,
			state: 'SUSPENDED',
		});
		const active = {...suspended, state: 'ACTIVE' as const};
		network.use(
			mockOrderVersions([suspended]),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
			mockResumeProcessDefinitionsEndpoint({
				schema: z.strictObject({
					processDefinitionKey: z.literal(suspended.processDefinitionKey),
					includeProcessInstances: z.literal(false),
				}),
				successResponse: HttpResponse.json({
					processDefinitions: [
						{processDefinitionKey: suspended.processDefinitionKey, processDefinitionVersion: 1, outcome: 'RESUMED'},
					],
					batchOperationKey: null,
				}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(active)}),
		);
		await operatePreviewProcessesPage.goto(
			'?active=true&process=order&version=1&enableProcessDefinitionSuspension=true',
		);

		await expect(operatePreviewProcessesPage.suspendedBadge).toBeVisible();
		await operatePreviewProcessesPage.resumeDefinitionButton('Order process - Version 1').click();
		network.use(mockOrderVersions([active]));
		await operatePreviewProcessesPage.confirmResumptionButton.click();

		await expect(operatePreviewProcessesPage.notification('Version 1 resumed')).toBeVisible();
		await expect(operatePreviewProcessesPage.suspendedBadge).toBeHidden();
		await expect(operatePreviewProcessesPage.suspendDefinitionButton('Order process - Version 1')).toBeEnabled();
	});

	test('should open the batch operation that suspends the running instances of a suspended version', async ({
		network,
		page,
		operatePreviewProcessesPage,
	}) => {
		const active = createProcessDefinition({
			processDefinitionId: 'order',
			name: 'Order process',
			processDefinitionKey: '2251799813685279',
			version: 1,
		});
		const suspended = {...active, state: 'SUSPENDED' as const};
		network.use(
			mockOrderVersions([active]),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
			mockSuspendProcessDefinitionsEndpoint({
				schema: z.strictObject({
					processDefinitionKey: z.literal(active.processDefinitionKey),
					includeProcessInstances: z.literal(true),
				}),
				successResponse: HttpResponse.json({
					processDefinitions: [
						{processDefinitionKey: active.processDefinitionKey, processDefinitionVersion: 1, outcome: 'SUSPENDED'},
					],
					batchOperationKey: '2251799813685999',
				}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(suspended)}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: '2251799813685999'})),
			}),
		);
		await operatePreviewProcessesPage.goto(
			'?active=true&process=order&version=1&enableProcessDefinitionSuspension=true',
		);

		await operatePreviewProcessesPage.suspendDefinitionButton('Order process - Version 1').click();
		await operatePreviewProcessesPage.includeRunningInstancesInSuspension();
		network.use(mockOrderVersions([suspended]));
		await operatePreviewProcessesPage.confirmSuspensionButton.click();
		await expect(operatePreviewProcessesPage.notification('Version 1 suspended')).toBeVisible();
		await expect(operatePreviewProcessesPage.suspendedBadge).toBeVisible();
		await operatePreviewProcessesPage.operationDetailsButton.click();

		await expect(page).toHaveURL(/\/operate\/batch-operations\/2251799813685999$/);
	});

	test('should not offer definition suspension without the feature flag', async ({
		network,
		operatePreviewProcessesPage,
	}) => {
		network.use(
			mockSuspendedAndDeletedVersions(),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operatePreviewProcessesPage.goto('?active=true&process=order&version=3');

		await expect(operatePreviewProcessesPage.deleteDefinitionButton('Order process - Version 3')).toBeEnabled();
		await expect(operatePreviewProcessesPage.suspendedBadge).toBeHidden();
		await expect(operatePreviewProcessesPage.resumeDefinitionButton('Order process - Version 3')).toBeHidden();
		await operatePreviewProcessesPage.versionCombobox.click();
		await expect(operatePreviewProcessesPage.versionOption('3')).toBeVisible();
		await expect(operatePreviewProcessesPage.versionOption('2')).toBeVisible();
		await expect(operatePreviewProcessesPage.versionOption('1 (Deleted)')).toBeVisible();
	});

	test('should not mark suspended versions in the Operations Log without the feature flag', async ({
		network,
		operateOperationsLogPage,
	}) => {
		network.use(
			mockSuspendedAndDeletedVersions(),
			mockQueryDecisionDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse()),
			}),
			mockQueryAuditLogsEndpoint({successResponse: HttpResponse.json(createQueryAuditLogsResponse())}),
		);
		await operateOperationsLogPage.goto('?process=order&version=3');

		await expect(operateOperationsLogPage.versionCombobox).toBeEnabled();
		await operateOperationsLogPage.versionCombobox.click();
		await expect(operateOperationsLogPage.versionOption('3')).toBeVisible();
		await expect(operateOperationsLogPage.versionOption('1 (Deleted)')).toBeVisible();
	});

	test.describe('batch modification mode', () => {
		test.use({
			handlers: [[...batchMoveScenarioHandlers, ...defaultOperatePreviewProcessesHandlers], {scope: 'test'}],
		});

		test('should enter batch modification mode, select a target, and exit', async ({
			operatePreviewProcessesPage,
			page,
		}) => {
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a&elementId=task-1');

			await operatePreviewProcessesPage.selectInstance('1');
			await page.getByRole('button', {name: 'Move'}).click();
			await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();

			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeDisabled();

			await page.locator('[data-element-id="end_event"]').click();
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();

			await page.getByRole('button', {name: 'Exit'}).click();
			await operatePreviewProcessesPage.exitConfirmation.getByRole('button', {name: 'Exit'}).click();

			await expect(operatePreviewProcessesPage.batchModeTitle).toBeHidden();
		});

		test('should keep the planned move when canceling browser back in batch modification mode', async ({
			operatePreviewProcessesPage,
			page,
			enableOperateDesignSystem,
		}) => {
			test.skip(
				!enableOperateDesignSystem,
				'Carbon batch mode only interrupts page changes; browser back passes through without a confirmation',
			);
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a');
			await page.getByRole('combobox', {name: 'Element', exact: true}).click();
			await page.getByRole('option', {name: 'Review invoice', exact: true}).click();
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe('task-1');

			await planBatchMove({page, operatePreviewProcessesPage});

			await page.goBack();
			await expect(operatePreviewProcessesPage.exitConfirmation).toBeVisible();
			await operatePreviewProcessesPage.exitConfirmation.getByRole('button', {name: 'Cancel'}).click();

			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe('task-1');
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
		});

		test('should discard the planned move when confirming browser back in batch modification mode', async ({
			operatePreviewProcessesPage,
			page,
			enableOperateDesignSystem,
		}) => {
			test.skip(
				!enableOperateDesignSystem,
				'Carbon batch mode only interrupts page changes; browser back passes through without a confirmation',
			);
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a');
			await page.getByRole('combobox', {name: 'Element', exact: true}).click();
			await page.getByRole('option', {name: 'Review invoice', exact: true}).click();
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe('task-1');

			await planBatchMove({page, operatePreviewProcessesPage});

			await page.goBack();
			await expect(operatePreviewProcessesPage.exitConfirmation).toBeVisible();
			await operatePreviewProcessesPage.exitConfirmation.getByRole('button', {name: 'Exit'}).click();

			await expect(operatePreviewProcessesPage.batchModeTitle).toBeHidden();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeHidden();
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe(null);
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeHidden();
		});

		test('should show exit confirmation when navigating to another page and keep the plan on cancel', async ({
			operatePreviewProcessesPage,
			page,
		}) => {
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a&elementId=task-1');
			await planBatchMove({page, operatePreviewProcessesPage});

			await page.getByRole('link', {name: 'Dashboard', exact: true}).click();
			await expect(operatePreviewProcessesPage.exitConfirmation).toBeVisible();
			await operatePreviewProcessesPage.exitConfirmation.getByRole('button', {name: 'Cancel'}).click();

			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
		});

		test('should keep batch mode active when changing an unlocked state filter', async ({
			operatePreviewProcessesPage,
			page,
		}) => {
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a&elementId=task-1');
			await planBatchMove({page, operatePreviewProcessesPage});

			await operatePreviewProcessesPage.toggleStateFilter('Completed');

			await expect(operatePreviewProcessesPage.exitConfirmation).toHaveCount(0);
			await expect(page.getByRole('checkbox', {name: 'Completed'})).toBeChecked();
			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe('task-1');
		});

		test('should keep batch mode active when sorting instances table', async ({operatePreviewProcessesPage, page}) => {
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a&elementId=task-1');
			await planBatchMove({page, operatePreviewProcessesPage});

			await page.getByRole('button', {name: 'Sort by Name', exact: true}).click();

			await expect(operatePreviewProcessesPage.exitConfirmation).toHaveCount(0);
			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe('task-1');
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
		});

		test('should keep the planned move when sorting from legacy aliases and going back', async ({
			operatePreviewProcessesPage,
			page,
		}) => {
			await operatePreviewProcessesPage.goto(
				'?processDefinitionId=my_simple_process&processDefinitionVersion=1&tenantId=tenant-a&elementId=task-1',
			);
			await planBatchMove({page, operatePreviewProcessesPage});

			await page.getByRole('button', {name: 'Sort by Name', exact: true}).click();
			await page.goBack();

			await expect(operatePreviewProcessesPage.exitConfirmation).toHaveCount(0);
			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
		});

		test('should keep the planned move for quoted boolean legacy aliases when sorting and going back', async ({
			operatePreviewProcessesPage,
			page,
		}) => {
			await operatePreviewProcessesPage.goto(
				'?processDefinitionId=%22true%22&processDefinitionVersion=1&tenantId=tenant-a&elementId=task-1',
			);
			await planBatchMove({page, operatePreviewProcessesPage});

			await page.getByRole('button', {name: 'Sort by Name', exact: true}).click();
			await page.goBack();

			await expect(operatePreviewProcessesPage.exitConfirmation).toHaveCount(0);
			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toBeVisible();
		});

		test('should keep tenant filter enabled and stay in mode when tenant changes', async ({
			network,
			operatePreviewProcessesPage,
			page,
		}) => {
			network.use(
				mockCurrentUserEndpoint({
					successResponse: HttpResponse.json(
						createCurrentUser({
							tenants: [
								{tenantId: 'tenant-a', name: 'Tenant A', description: null},
								{tenantId: 'tenant-b', name: 'Tenant B', description: null},
							],
						}),
					),
				}),
				mockSystemConfigurationEndpoint({
					successResponse: HttpResponse.json(
						createSystemConfiguration({
							components: {active: ['operate']},
							deployment: {
								isMultiTenancyEnabled: true,
								isTenantsApiEnabled: true,
								isWaitStatesEnabled: true,
								maxRequestSize: 0,
							},
						}),
					),
				}),
			);
			await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a&elementId=task-1');
			await planBatchMove({page, operatePreviewProcessesPage});

			await expect(page.getByRole('combobox', {name: 'Select a tenant'})).toBeEnabled();
			await page.getByRole('combobox', {name: 'Select a tenant'}).click();
			await page.getByRole('option', {name: 'Tenant B'}).click();

			await expect(operatePreviewProcessesPage.exitConfirmation).toHaveCount(0);
			await expect(operatePreviewProcessesPage.batchModeTitle).toBeVisible();
			await expect.poll(() => new URL(page.url()).searchParams.get('tenantId')).toBe('tenant-b');
			await expect(page.getByRole('button', {name: 'Review Modification'})).toBeDisabled();
			await expect(page.getByText(operatePreviewProcessesPage.batchMoveScheduledText, {exact: true})).toHaveCount(0);
			await expect.poll(() => new URL(page.url()).searchParams.get('process')).toBe(null);
			await expect.poll(() => new URL(page.url()).searchParams.get('version')).toBe(null);
			await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBe(null);
		});
	});
});
