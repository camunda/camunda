/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {http, HttpResponse} from 'msw';
import {
	endpoints as apiEndpoints,
	queryProcessDefinitionsRequestBodySchema,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockCurrentUserEndpoint,
	mockLicenseEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createGetProcessDefinitionStatisticsResponse,
	createProcessDefinitionStatistic,
} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {BPMN_XML as MOVE_BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';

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

test('should have no accessibility violations on the processes page with instances', async ({
	network,
	operatePreviewProcessesPage,
	makeAxeBuilder,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: [createProcessInstance()]})),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
	);

	await operatePreviewProcessesPage.goto('?active=true');
	await expect(operatePreviewProcessesPage.nameFilter).toBeVisible();
	await expect(operatePreviewProcessesPage.instancesTable).toBeVisible();
	await expect(operatePreviewProcessesPage.instancesTable.getByRole('link', {name: '2251799813685280'})).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test('should have no accessibility violations on the processes page with the bulk actions bar', async ({
	page,
	network,
	operatePreviewProcessesPage,
	makeAxeBuilder,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '2251799813700001'})]}),
			),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
	);

	await operatePreviewProcessesPage.goto('?active=true');
	await operatePreviewProcessesPage.instancesTable
		.getByRole('checkbox', {name: 'Select instance 2251799813700001'})
		.click({force: true});
	await expect(page.getByText('1 instance selected')).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test('should have no accessibility violations on the processes page with a selected process', async ({
	network,
	operatePreviewProcessesPage,
	makeAxeBuilder,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [createProcessDefinition({processDefinitionId: 'order', name: 'Order process', version: 1})],
				}),
			),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
		}),
	);

	await operatePreviewProcessesPage.goto('?active=true&process=order&version=1');
	const panel = operatePreviewProcessesPage.diagramPanel;
	await expect(panel.getByRole('button', {name: /Process ID/})).toBeVisible();
	await expect(panel.getByRole('region', {name: 'Diagram', exact: true})).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test('should have no accessibility violations with the process definition deletion dialog open', async ({
	network,
	operatePreviewProcessesPage,
	page,
	makeAxeBuilder,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			schema: queryProcessDefinitionsRequestBodySchema.refine(({filter}) => filter?.state !== 'DRAINING'),
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [createProcessDefinition({processDefinitionId: 'order', name: 'Order process', version: 1})],
				}),
			),
			failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items: []})),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
		}),
	);

	await operatePreviewProcessesPage.goto('?active=true&process=order&version=1');
	const panel = operatePreviewProcessesPage.diagramPanel;
	await expect(panel.getByRole('button', {name: /Process ID/})).toBeVisible();
	await expect(panel.getByRole('region', {name: 'Diagram', exact: true})).toBeVisible();
	await panel.getByRole('button', {name: 'Delete Process Definition "Order process - Version 1"'}).click();
	await expect(page.getByRole('dialog')).toBeVisible();

	const results = await makeAxeBuilder().analyze();
	expect(results.violations).toEqual([]);
});

test('should have no accessibility violations with a suspended process definition and its resume dialog open', async ({
	network,
	operatePreviewProcessesPage,
	makeAxeBuilder,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			schema: queryProcessDefinitionsRequestBodySchema.refine(({filter}) => filter?.state !== 'DRAINING'),
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [
						createProcessDefinition({
							processDefinitionId: 'order',
							name: 'Order process',
							version: 1,
							state: 'SUSPENDED',
						}),
					],
				}),
			),
			failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items: []})),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
		}),
	);

	await operatePreviewProcessesPage.goto('?active=true&process=order&version=1&enableProcessDefinitionSuspension=true');
	await expect(operatePreviewProcessesPage.diagram).toBeVisible();
	await expect(operatePreviewProcessesPage.suspendedBadge).toBeVisible();
	expect((await makeAxeBuilder().analyze()).violations).toEqual([]);

	await operatePreviewProcessesPage.resumeDefinitionButton('Order process - Version 1').click();
	await expect(operatePreviewProcessesPage.resumptionDialog).toBeVisible();
	expect((await makeAxeBuilder().analyze()).violations).toEqual([]);
});

test('should have no accessibility violations in batch modification mode and its helper dialog', async ({
	network,
	operatePreviewProcessesPage,
	page,
	makeAxeBuilder,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [
						createProcessDefinition({
							processDefinitionId: 'my_simple_process',
							tenantId: 'tenant-a',
							name: 'Invoice process',
							version: 1,
						}),
					],
				}),
			),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessInstancesResponse({
					items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
				}),
			),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(MOVE_BPMN_XML)}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json(
				createGetProcessDefinitionStatisticsResponse([
					createProcessDefinitionStatistic({elementId: 'task-1', active: 1}),
				]),
			),
		}),
	);

	await operatePreviewProcessesPage.goto('?process=my_simple_process&version=1&tenantId=tenant-a&elementId=task-1');
	await operatePreviewProcessesPage.instancesTable.getByRole('checkbox', {name: 'Select instance 1'}).click();
	await page.getByRole('button', {name: 'Move'}).click();
	await expect(page.getByRole('dialog')).toBeVisible();

	const helperResults = await makeAxeBuilder().analyze();
	expect(helperResults.violations).toEqual([]);

	await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();
	await page.locator('[data-element-id="end_event"]').click();
	await expect(page.getByText('Review the modification to confirm it', {exact: false})).toBeVisible();
	await expect(page.getByRole('button', {name: 'Review Modification'})).toBeEnabled();

	const modeResults = await makeAxeBuilder().analyze();
	expect(modeResults.violations).toEqual([]);
});

test.describe('Element filter', () => {
	test.beforeEach(({network}) => {
		network.use(
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
			}),
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
			}),
			mockLicenseEndpoint({
				successResponse: HttpResponse.json(createLicense()),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({processDefinitionId: 'order', name: 'Order process', version: 1})],
					}),
				),
			}),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
			}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
	});

	test('should have no accessibility violations with a selected element filter', async ({
		network,
		operatePreviewProcessesPage,
		makeAxeBuilder,
	}) => {
		network.use(mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}));

		await operatePreviewProcessesPage.goto('?active=true&process=order&version=1&elementId=start');
		await expect(operatePreviewProcessesPage.elementFilter).toContainText('Start');

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations when the diagram XML fails to load', async ({
		network,
		page,
		operatePreviewProcessesPage,
		makeAxeBuilder,
	}) => {
		network.use(mockGetProcessDefinitionXmlEndpoint({successResponse: new HttpResponse(null, {status: 503})}));

		await operatePreviewProcessesPage.goto('?active=true&process=order&version=1&elementId=start');
		await expect(operatePreviewProcessesPage.elementFilter).toBeDisabled();
		await expect(page.getByRole('button', {name: 'Retry loading elements'})).toBeVisible({timeout: 15000});
		await expect(page.getByRole('button', {name: 'Clear element filter'})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations when the selected definition lookup fails', async ({
		network,
		page,
		operatePreviewProcessesPage,
		makeAxeBuilder,
	}) => {
		network.use(
			http.post(apiEndpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
				const body = queryProcessDefinitionsRequestBodySchema.parse(await request.json());
				const processFilter = body.filter?.processDefinitionId;
				return (typeof processFilter === 'string' ? processFilter : processFilter?.$eq) === 'order'
					? new HttpResponse(null, {status: 503})
					: HttpResponse.json(
							createQueryProcessDefinitionsResponse({
								items: [createProcessDefinition({processDefinitionId: 'order', name: 'Order process', version: 1})],
							}),
						);
			}),
		);

		await operatePreviewProcessesPage.goto('?active=true&process=order&version=1&elementId=start');
		await expect(operatePreviewProcessesPage.elementFilter).toBeDisabled();
		await expect(page.getByRole('button', {name: 'Retry loading elements'})).toBeVisible({timeout: 15000});

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});

test.describe('Variables filter', () => {
	test.beforeEach(({network}) => {
		network.use(
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
			}),
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
			}),
			mockLicenseEndpoint({
				successResponse: HttpResponse.json(createLicense()),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
			}),
		);
	});

	test('should have no accessibility violations in the inline variable filter fields with a validation error', async ({
		page,
		operatePreviewProcessesPage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessesPage.goto('?active=true');
		await operatePreviewProcessesPage.addVariablesFilter();
		await page.getByRole('textbox', {name: 'Name', exact: true}).fill('status');
		await expect(page.getByText('Value has to be filled')).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});

	test('should have no accessibility violations in the variable condition modal with a validation error', async ({
		page,
		operatePreviewProcessesPage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessesPage.goto('?active=true');
		await operatePreviewProcessesPage.addVariablesFilter();
		await page.getByRole('button', {name: 'Add condition'}).click();
		await expect(operatePreviewProcessesPage.variableFilterDialog).toBeVisible();

		const modalResults = await makeAxeBuilder().include('[role="dialog"]').analyze();
		expect(modalResults.violations).toEqual([]);

		await operatePreviewProcessesPage.variableFilterDialog.getByRole('button', {name: 'Apply'}).click();
		await expect(operatePreviewProcessesPage.variableFilterDialog.getByText('Value is required')).toBeVisible();

		const errorResults = await makeAxeBuilder().include('[role="dialog"]').analyze();
		expect(errorResults.violations).toEqual([]);
	});

	test('should have no accessibility violations with several variable conditions applied', async ({
		page,
		operatePreviewProcessesPage,
		makeAxeBuilder,
	}) => {
		await operatePreviewProcessesPage.goto('?active=true');
		await operatePreviewProcessesPage.addVariablesFilter();
		await page.getByRole('button', {name: 'Add condition'}).click();
		const dialog = operatePreviewProcessesPage.variableFilterDialog;
		await dialog.getByRole('textbox', {name: 'Name', exact: true}).fill('status');
		await dialog.getByRole('textbox', {name: 'Value', exact: true}).fill('"open"');
		await dialog.getByRole('button', {name: 'Add condition'}).click();
		await dialog.getByRole('textbox', {name: 'Name', exact: true}).last().fill('retries');
		await dialog.getByRole('combobox', {name: 'Operator'}).last().click();
		await page.getByRole('option', {name: 'exists', exact: true}).click();
		await dialog.getByRole('button', {name: 'Apply'}).click();
		await expect(page.getByRole('list', {name: 'Active variable filters'})).toBeVisible();
		await expect(page.getByRole('button', {name: 'Edit conditions'})).toBeVisible();

		const results = await makeAxeBuilder().analyze();
		expect(results.violations).toEqual([]);
	});
});
