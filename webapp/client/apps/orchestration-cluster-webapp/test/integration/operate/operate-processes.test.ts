/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {delay, http, HttpResponse} from 'msw';
import {z} from 'zod';
import {
	endpoints as apiEndpoints,
	queryProcessDefinitionsRequestBodySchema,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockCurrentUserEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockLicenseEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockSystemConfigurationEndpoint,
	mockCreateCancellationBatchOperationEndpoint,
	mockCreateModificationBatchOperationEndpoint,
	mockCreateMigrationBatchOperationEndpoint,
	mockGetBatchOperationEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockQueryElementInstanceInspectionEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockDeleteResourceEndpoint,
	mockGetProcessDefinitionEndpoint,
	mockSuspendProcessDefinitionsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryVariablesEndpoint,
	mockQueryAgentInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {createCallHierarchy} from '#/shared-test-modules/api-mocks/call-hierarchy';
import {
	createBatchOperationItem,
	createBatchOperation,
	createQueryBatchOperationItemsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {
	createPaginatedResponse,
	createProblemDetails,
	isCursorForwardPagination,
} from '#/shared-test-modules/api-mocks/shared';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {
	createGetProcessDefinitionStatisticsResponse,
	createProcessDefinitionStatistic,
} from '#/shared-test-modules/api-mocks/process-definition-statistics';

const PROCESS_INSTANCE_XML =
	'<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="order-process"><callActivity id="call-activity" /></process></definitions>';

function getProcessInstanceShellHandlers({
	processInstance = createProcessInstance({
		processInstanceKey: '1001',
		processDefinitionName: 'Order Process',
		hasIncident: false,
	}),
	callHierarchy = [],
}: {
	processInstance?: ReturnType<typeof createProcessInstance>;
	callHierarchy?: ReturnType<typeof createCallHierarchy>[];
} = {}) {
	return [
		mockGetProcessInstanceEndpoint({
			successResponse: HttpResponse.json(processInstance),
		}),
		mockGetProcessInstanceCallHierarchyEndpoint({
			successResponse: HttpResponse.json(callHierarchy),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(PROCESS_INSTANCE_XML)}),
		mockQueryElementInstancesEndpoint({successResponse: HttpResponse.json(createPaginatedResponse())}),
		mockQueryVariablesEndpoint({successResponse: HttpResponse.json(createPaginatedResponse())}),
		mockQueryAgentInstancesEndpoint({successResponse: HttpResponse.json(createPaginatedResponse())}),
	] as const;
}

test.beforeEach(async ({network}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser()),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process'})],
				}),
			),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessInstancesResponse({
					items: [
						createProcessInstance({processInstanceKey: '1001', processDefinitionName: 'Order Process'}),
						createProcessInstance({processInstanceKey: '1002', processDefinitionName: 'Payment Process'}),
					],
				}),
			),
		}),
		mockGetProcessInstanceWaitStateStatisticsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockQueryElementInstanceInspectionEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
	);
});

test.describe('Operate processes page', () => {
	test('should migrate a selected process instance and list the target version', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const definitions = [
			createProcessDefinition({
				processDefinitionId: 'my_simple_process',
				processDefinitionKey: '123',
				version: 1,
			}),
			createProcessDefinition({
				processDefinitionId: 'my_simple_process',
				processDefinitionKey: '124',
				version: 2,
			}),
		];
		let isTargetDeployed = false;
		network.use(
			http.post(apiEndpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
				const isOtherProcessesQuery = z
					.object({filter: z.object({processDefinitionId: z.object({$neq: z.string()})})})
					.safeParse(await request.json()).success;
				const deployedDefinitions = isTargetDeployed ? definitions : definitions.slice(0, 1);
				return HttpResponse.json(
					createQueryProcessDefinitionsResponse({items: isOtherProcessesQuery ? [] : deployedDefinitions}),
				);
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
			mockCreateMigrationBatchOperationEndpoint({
				schema: z.object({
					filter: z.object({
						processDefinitionKey: z.strictObject({$eq: z.literal('123')}),
						processInstanceKey: z.strictObject({$in: z.tuple([z.literal('1001')])}),
					}),
					migrationPlan: z.strictObject({
						targetProcessDefinitionKey: z.literal('124'),
						mappingInstructions: z.tuple([
							z.strictObject({sourceElementId: z.literal('task-1'), targetElementId: z.literal('task-1')}),
						]),
					}),
				}),
				successResponse: HttpResponse.json(
					{batchOperationKey: 'migration-1', batchOperationType: 'MIGRATE_PROCESS_INSTANCE'},
					{status: 202},
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);

		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true&process=my_simple_process&version=1');
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();
		isTargetDeployed = true;
		await page.getByRole('checkbox', {name: 'Select instance 1001'}).check({force: true});
		await operateProcessesPage.migrateButton.click();
		await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();
		await page.getByRole('button', {name: 'Next'}).click();
		await expect(page.getByText('Migration step 2 - confirm')).toBeVisible();
		await expect(page).toHaveTitle('Operate: Process Instances');
		await page.getByRole('button', {name: 'Confirm'}).click();
		const confirmation = page.getByRole('dialog', {name: 'Migration confirmation'});
		await confirmation.getByRole('textbox', {name: 'Type MIGRATE to confirm'}).fill('MIGRATE');
		await confirmation.getByRole('button', {name: 'Confirm'}).click();

		await expect(page.getByText('The batch operation "Migrate Process Instance" has been started')).toBeVisible();
		await expect(page.getByText('Migration step 2 - confirm')).toHaveCount(0);
		await expect(page).toHaveURL(/process=my_simple_process/);
		await expect(page).toHaveURL(/version=2/);
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();
		await expect(page.getByRole('status').getByText('Process could not be found')).toHaveCount(0);
	});

	test('should move a selected process instance and keep the filters and selection', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({
								processDefinitionId: 'my_simple_process',
								processDefinitionKey: '123',
								name: 'Invoice process',
								version: 1,
							}),
						],
					}),
				),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createGetProcessDefinitionStatisticsResponse([
						createProcessDefinitionStatistic({elementId: 'task-1', active: 1}),
					]),
				),
			}),
			mockCreateModificationBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					{batchOperationKey: 'batch-modification-1', batchOperationType: 'MODIFY_PROCESS_INSTANCE'},
					{status: 202},
				),
			}),
			mockGetBatchOperationEndpoint({successResponse: HttpResponse.json(createBatchOperation())}),
		);
		const frameTitle = page.getByTestId('frame-container').getByText('Batch Modification Mode', {exact: true});

		await test.step('enter batch modification mode', async () => {
			await operateProcessesPage.goto(
				'?active=true&suspended=true&incidents=true&process=my_simple_process&version=1&elementId=task-1',
			);
			await page.getByRole('checkbox', {name: 'Select instance 1001'}).check({force: true});
			await operateProcessesPage.moveButton.click();
			await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();

			await expect(frameTitle).toBeVisible();
			await expect(operateProcessesPage.reviewModificationButton).toBeDisabled();
		});

		await test.step('select the target and stay in the mode when leaving is cancelled', async () => {
			await operateProcessesPage.targetElement('end_event').click();

			await expect(operateProcessesPage.reviewModificationButton).toBeEnabled();

			await page.getByRole('link', {name: 'View instance 1001'}).click({force: true});
			const exitConfirmation = page.getByRole('dialog', {name: 'Exit batch modification mode'});
			await exitConfirmation.getByRole('button', {name: 'Cancel'}).click();

			await expect(frameTitle).toBeVisible();
			await expect(page).toHaveURL(/process=my_simple_process.*version=1.*elementId=task-1/);
		});

		await test.step('apply the move', async () => {
			await operateProcessesPage.reviewModificationButton.click();
			await expect(page.getByRole('dialog')).toContainText('Invoice process');
			const submitted = page.waitForRequest((request) => request.url().endsWith('/v2/process-instances/modification'));
			await page.getByRole('dialog').getByRole('button', {name: 'Apply'}).click();

			const body = (await submitted).postDataJSON();
			expect(body).toMatchObject({
				filter: {
					processDefinitionId: {$eq: 'my_simple_process'},
					processInstanceKey: {$in: ['1001']},
					state: {$eq: 'ACTIVE'},
					$or: [
						{state: {$eq: 'ACTIVE'}, hasIncident: false},
						{state: {$eq: 'SUSPENDED'}},
						{hasIncident: true, state: {$neq: 'SUSPENDED'}},
					],
				},
				moveInstructions: [{sourceElementId: 'task-1', targetElementId: 'end_event'}],
			});
			await expect(frameTitle).not.toBeVisible();
			await expect(page).toHaveURL(/process=my_simple_process.*version=1.*elementId=task-1/);
			await expect(page.getByRole('checkbox', {name: 'Select instance 1001'})).toBeChecked();
		});
	});

	test('should recover from a forbidden deletion, then delete and show the deleted definition', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const definition = createProcessDefinition({
			name: 'Order Process',
			processDefinitionId: 'order-process',
			processDefinitionKey: '2251799813685279',
			tenantId: 'tenant-a',
			version: 2,
		});
		const mockSelectedDefinition = (selected: typeof definition) =>
			mockQueryProcessDefinitionsEndpoint({
				schema: queryProcessDefinitionsRequestBodySchema.refine((body) => body.filter?.state !== 'DRAINING'),
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items: [selected]})),
				failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			});
		network.use(
			mockSelectedDefinition(definition),
			mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
			mockDeleteResourceEndpoint({successResponse: new HttpResponse(null, {status: 403})}),
		);
		await operateProcessesPage.goto('?process=order-process&version=2&tenantId=tenant-a&businessId=order-1');
		const dialog = page.getByRole('dialog');
		const action = page.getByRole('button', {name: 'Delete Process Definition "Order Process - Version 2"'});

		await test.step('notify about a forbidden deletion', async () => {
			await action.click();
			await expect(dialog).toContainText('Order Process - Version 2');
			await expect(dialog.getByRole('button', {name: 'Delete'})).toBeDisabled();
			await dialog.getByText('Yes, I confirm I want to delete this process definition.').click();
			await dialog.getByRole('button', {name: 'Delete'}).click();

			await expect(page.getByText("You don't have permission to perform this operation")).toBeVisible();
			await expect(action).toBeEnabled();
		});

		await test.step('delete the definition and refresh the header', async () => {
			network.use(
				mockDeleteResourceEndpoint({
					successResponse: HttpResponse.json({resourceKey: definition.processDefinitionKey, batchOperation: null}),
				}),
			);
			await action.click();
			await dialog.getByText('Yes, I confirm I want to delete this process definition.').click();
			const submitted = page.waitForRequest(
				(request) =>
					request.method() === 'POST' &&
					request.url().endsWith(`/v2/resources/${definition.processDefinitionKey}/deletion`),
			);
			network.use(mockSelectedDefinition({...definition, state: 'DELETED'}));
			await dialog.getByRole('button', {name: 'Delete'}).click();

			expect((await submitted).postDataJSON()).toEqual({deleteHistory: true});
			await expect(page.getByText('Operation created', {exact: true})).toBeVisible();
			await expect(page.getByText('Deleted', {exact: true})).toBeVisible();
			await expect(
				page.getByRole('button', {name: 'Delete Process Definition History "Order Process - Version 2"'}),
			).toBeEnabled();
			const search = new URL(page.url()).searchParams;
			expect(search.get('process')).toBe('order-process');
			expect(search.get('version')).toBe('2');
			expect(search.get('tenantId')).toBe('tenant-a');
			expect(search.get('businessId')).toBe('order-1');
		});
	});

	test('should show a suspended version only once Operate reports it as suspended', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const latest = createProcessDefinition({
			name: 'Order Process',
			processDefinitionId: 'order-process',
			processDefinitionKey: '2251799813685279',
			version: 2,
		});
		const previous = {...latest, processDefinitionKey: '2251799813685111', version: 1};
		const mockVersions = (items: (typeof latest)[]) =>
			mockQueryProcessDefinitionsEndpoint({
				schema: queryProcessDefinitionsRequestBodySchema.refine((body) => body.filter?.state !== 'DRAINING'),
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
				failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			});
		network.use(
			mockVersions([latest, previous]),
			mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
			mockSuspendProcessDefinitionsEndpoint({
				schema: z.strictObject({
					processDefinitionKey: z.literal(latest.processDefinitionKey),
					includeProcessInstances: z.literal(false),
				}),
				successResponse: HttpResponse.json({
					processDefinitions: [
						{processDefinitionKey: latest.processDefinitionKey, processDefinitionVersion: 2, outcome: 'SUSPENDED'},
					],
					batchOperationKey: null,
				}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(latest), once: true}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json({...latest, state: 'SUSPENDED'})}),
		);
		await operateProcessesPage.goto(
			'?process=order-process&version=2&active=true&enableProcessDefinitionSuspension=true',
		);
		const suspendAction = page.getByRole('button', {name: 'Suspend Process Definition "Order Process - Version 2"'});
		const toast = page.getByText('Version 2 suspended', {exact: true});

		await test.step('keep the action pending while the index still reports the version as active', async () => {
			await suspendAction.click();
			const dialog = page.getByRole('dialog', {name: 'Suspend Process Definition'});
			await expect(
				dialog.getByRole('checkbox', {name: 'Also suspend the running process instances of this version'}),
			).not.toBeChecked();
			const lagging = page.waitForResponse(
				(response) =>
					response.request().method() === 'GET' &&
					response.url().endsWith(`/v2/process-definitions/${latest.processDefinitionKey}`),
			);
			network.use(mockVersions([{...latest, state: 'SUSPENDED'}, previous]));
			await dialog.getByRole('button', {name: 'Suspend', exact: true}).click();
			expect((await (await lagging).json()).state).toBe('ACTIVE');

			await expect(suspendAction).toBeDisabled();
			await expect(toast).toBeHidden();
		});

		await test.step('show the result together with the suspended header once the index catches up', async () => {
			await expect(toast).toBeVisible();
			await expect(page.getByText('Version 1 is now the latest active version', {exact: true})).toBeVisible();
			await expect(
				page.getByRole('button', {
					name: 'This process definition is suspended. No new process instances can be started from it until it is resumed.',
				}),
			).toBeVisible();
			await expect(
				page.getByRole('button', {name: 'Resume Process Definition "Order Process - Version 2"'}),
			).toBeEnabled();
			await operateProcessesPage.versionCombobox.click();
			await expect(page.getByRole('option', {name: '2 (Suspended)'})).toBeVisible();
			await expect(page.getByRole('option', {name: '1 (Latest active)'})).toBeVisible();
		});
	});

	test('should not offer definition suspension without the feature flag', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const suspended = createProcessDefinition({
			name: 'Order Process',
			processDefinitionId: 'order-process',
			processDefinitionKey: '2251799813685279',
			version: 2,
			state: 'SUSPENDED',
		});
		network.use(
			mockQueryProcessDefinitionsEndpoint({
				schema: queryProcessDefinitionsRequestBodySchema.refine((body) => body.filter?.state !== 'DRAINING'),
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [suspended, {...suspended, processDefinitionKey: '2251799813685111', version: 1, state: 'ACTIVE'}],
					}),
				),
				failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
			mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operateProcessesPage.goto('?process=order-process&version=2&active=true');

		await expect(
			page.getByRole('button', {name: 'Delete Process Definition "Order Process - Version 2"'}),
		).toBeEnabled();
		await expect(
			page.getByRole('button', {
				name: 'This process definition is suspended. No new process instances can be started from it until it is resumed.',
			}),
		).toBeHidden();
		await expect(
			page.getByRole('button', {name: 'Resume Process Definition "Order Process - Version 2"'}),
		).toBeHidden();
		await operateProcessesPage.versionCombobox.click();
		await expect(page.getByRole('option', {name: '2', exact: true})).toBeVisible();
		await expect(page.getByRole('option', {name: '1', exact: true})).toBeVisible();
	});

	test('should cancel all matching instances and discard selection after acceptance', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockCreateCancellationBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					{batchOperationKey: 'batch-op-1', batchOperationType: 'CANCEL_PROCESS_INSTANCE'},
					{status: 202},
				),
			}),
			mockGetBatchOperationEndpoint({successResponse: HttpResponse.json(createBatchOperation())}),
		);
		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true');
		await page.getByRole('checkbox', {name: 'Select all items'}).check({force: true});
		await page.getByRole('button', {name: 'Cancel', exact: true}).click();
		await expect(page.getByRole('dialog')).toContainText(
			'In case there are called instances, these will be canceled too.',
		);
		const submitted = page.waitForRequest(
			(request) => request.method() === 'POST' && request.url().endsWith('/v2/process-instances/cancellation'),
		);
		await page.getByRole('dialog').getByRole('button', {name: 'Apply'}).click();
		expect((await submitted).postDataJSON()).toEqual({
			filter: {
				$or: [
					{state: {$eq: 'ACTIVE'}, hasIncident: false},
					{state: {$eq: 'SUSPENDED'}},
					{hasIncident: true, state: {$neq: 'SUSPENDED'}},
				],
			},
		});
		await expect(page.getByText('The batch operation "Cancel Process Instance" has been started')).toBeVisible();
		await expect(page.getByRole('checkbox', {name: 'Select all items'})).not.toBeChecked();
	});

	test('should render the filters panel with the process combobox', async ({page, operateProcessesPage}) => {
		await operateProcessesPage.goto();

		await expect(operateProcessesPage.filtersPanel).toBeVisible();
		await expect(operateProcessesPage.processCombobox).toBeVisible();
		await expect(page).toHaveTitle('Operate: Process Instances');
	});

	test('should drop an unknown process from the URL and notify that it could not be found', async ({
		page,
		operateProcessesPage,
	}) => {
		await operateProcessesPage.goto('?processDefinitionId=testProcess&processDefinitionVersion=1');

		await expect(page.getByRole('status').getByText('Process could not be found')).toBeVisible();
		await expect(page).toHaveURL('/operate/processes');
		await expect(operateProcessesPage.processCombobox).toHaveValue('');

		await operateProcessesPage.goto('?process=testProcess&version=1&canceled=true&elementId=task-1');

		await expect(page).toHaveURL(/^[^?]*\/operate\/processes\?canceled=true&elementId=task-1$/);
		await expect(page.getByRole('checkbox', {name: 'Canceled'})).toBeChecked();
	});

	test('should preserve tenant filters and legacy Back behavior when clearing an unknown version', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const definitions = [
			createProcessDefinition({
				processDefinitionId: 'orders',
				processDefinitionKey: 'tenant-a-1',
				version: 1,
				tenantId: 'tenant-a',
			}),
			createProcessDefinition({
				processDefinitionId: 'orders',
				processDefinitionKey: 'tenant-b-2',
				version: 2,
				tenantId: 'tenant-b',
			}),
		];
		network.use(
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
			http.post(apiEndpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
				const {filter} = queryProcessDefinitionsRequestBodySchema.parse(await request.json());
				return HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: definitions.filter((definition) => !filter?.tenantId || definition.tenantId === filter.tenantId),
					}),
				);
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		await operateProcessesPage.goto('?tenantId=tenant-a&process=orders&version=1');
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();
		const previousUrl = page.url();
		await operateProcessesPage.goto('?tenantId=tenant-a&process=orders&version=2&canceled=true&elementId=task-1');

		const notFound = page.getByRole('status').getByText('Process could not be found');
		await expect(notFound).toHaveCount(1);
		await expect(page).toHaveURL('/operate/processes?tenantId=tenant-a&canceled=true&elementId=task-1');
		await expect(operateProcessesPage.processCombobox).toHaveValue('');
		await expect(page.getByRole('checkbox', {name: 'Canceled'})).toBeChecked();

		await page.goBack();
		await expect(notFound).toHaveCount(2);
		await expect(page).toHaveURL('/operate/processes?tenantId=tenant-a&canceled=true&elementId=task-1');
		await page.evaluate(() => window.history.go(-2));
		await expect(page).toHaveURL(previousUrl);
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();
	});

	test('should synchronize the element combobox and diagram with URL history and instance requests', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operateProcessesPage.goto('?process=order-process&version=1');
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();

		const selectedRequest = page.waitForRequest(
			(request) =>
				request.method() === 'POST' &&
				request.url().endsWith('/v2/process-instances/search') &&
				JSON.stringify(request.postDataJSON()).includes('"elementId"'),
		);
		await operateProcessesPage.elementCombobox.fill('Review invoice');
		await operateProcessesPage.elementCombobox.press('Enter');
		expect((await selectedRequest).postDataJSON().filter).toEqual(
			expect.objectContaining({
				processDefinitionId: {$eq: 'order-process'},
				processDefinitionVersion: 1,
				elementId: {$eq: 'task-1'},
				elementInstanceState: {$eq: 'ACTIVE'},
			}),
		);
		await expect(operateProcessesPage.elementCombobox).toHaveValue('Review invoice');
		await expect(operateProcessesPage.diagramElement('task-1')).toHaveClass(/op-selected/);
		expect(new URL(page.url()).searchParams.get('elementId')).toBe('task-1');

		await page.reload();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('Review invoice');
		await expect(operateProcessesPage.diagramElement('task-1')).toHaveClass(/op-selected/);
		await operateProcessesPage.diagramElement('end_event').click();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('end_event');
		await expect(operateProcessesPage.diagramElement('end_event')).toHaveClass(/op-selected/);
		await page.goBack();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('Review invoice');
		await page.goForward();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('end_event');

		await page.getByRole('button', {name: 'Clear selected item'}).last().click();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('');
		await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBeNull();
	});

	test('should keep a bookmarked element filter clearable when XML fails without hiding instances', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(mockGetProcessDefinitionXmlEndpoint({successResponse: new HttpResponse(null, {status: 503})}));
		await operateProcessesPage.goto('?process=order-process&version=1&elementId=task-1');
		await expect(operateProcessesPage.instancesTable).toBeVisible();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('task-1');
		await expect(operateProcessesPage.filtersPanel.getByRole('button', {name: 'Retry loading elements'})).toBeVisible({
			timeout: 15000,
		});
		await operateProcessesPage.filtersPanel.getByRole('button', {name: 'Clear element filter'}).click();
		await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBeNull();
		await expect(operateProcessesPage.instancesTable).toBeVisible();
	});

	test('should clear the element and diagram selection when the process version changes', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 1}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								processDefinitionKey: 'order-process-2',
								version: 2,
							}),
						],
					}),
				),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operateProcessesPage.goto('?process=order-process&version=1&elementId=task-1');
		await expect(operateProcessesPage.diagramElement('task-1')).toHaveClass(/op-selected/);
		await operateProcessesPage.versionCombobox.click();
		await page.getByRole('option', {name: 'All versions'}).click();
		await expect.poll(() => new URL(page.url()).searchParams.get('elementId')).toBeNull();
		await expect(operateProcessesPage.elementCombobox).toBeDisabled();
		await expect(page.getByText('There is more than one Version selected for Process "Order Process"')).toBeVisible();
	});

	test('should wait for a later tenant on the selected process before showing elements', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const tenantAVersions = Array.from({length: 1000}, (_, index) =>
			createProcessDefinition({
				name: 'Orders',
				processDefinitionId: 'orders',
				processDefinitionKey: `tenant-a-${index + 1}`,
				version: index + 1,
				tenantId: '<tenant-A>',
			}),
		);
		const otherDefinitions = Array.from({length: 999}, (_, index) =>
			createProcessDefinition({processDefinitionId: `other-${index}`, processDefinitionKey: `other-${index}`}),
		);
		network.use(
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
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(
					createCurrentUser({
						tenants: [
							{tenantId: '<tenant-A>', name: 'Tenant A', description: null},
							{tenantId: '<tenant-B>', name: 'Tenant B', description: null},
						],
					}),
				),
			}),
			http.post(apiEndpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
				const body = queryProcessDefinitionsRequestBodySchema.parse(await request.json());
				const filter = body.filter?.processDefinitionId;
				if ((typeof filter === 'string' ? filter : filter?.$eq) === 'orders') {
					if (isCursorForwardPagination(body.page) && body.page.after === 'orders-next') {
						await delay(1500);
						return HttpResponse.json(
							createQueryProcessDefinitionsResponse({
								items: [
									createProcessDefinition({
										name: 'Orders',
										processDefinitionId: 'orders',
										processDefinitionKey: 'tenant-b-1',
										version: 1,
										tenantId: '<tenant-B>',
									}),
									createProcessDefinition({
										name: 'Orders',
										processDefinitionId: 'orders',
										processDefinitionKey: 'tenant-b-1001',
										version: 1001,
										tenantId: '<tenant-B>',
									}),
								],
								page: {totalItems: 1002, hasMoreTotalItems: false},
							}),
						);
					}
					return HttpResponse.json(
						createQueryProcessDefinitionsResponse({
							items: tenantAVersions,
							page: {totalItems: 1002, hasMoreTotalItems: true, endCursor: 'orders-next'},
						}),
					);
				}
				return HttpResponse.json(
					isCursorForwardPagination(body.page) && body.page.after === 'global-next'
						? createQueryProcessDefinitionsResponse()
						: createQueryProcessDefinitionsResponse({
								items: [tenantAVersions[0]!, ...otherDefinitions],
								page: {totalItems: 2000, hasMoreTotalItems: true, endCursor: 'global-next'},
							}),
				);
			}),
		);
		await operateProcessesPage.goto('?tenantId=all&process=orders&version=1');
		await expect(operateProcessesPage.elementCombobox).toBeDisabled();
		await expect(page.getByTestId('diagram-spinner')).toBeVisible();
		await expect(page.getByText('Process "Orders" exists in more than one Tenant')).toBeVisible();
		await expect(operateProcessesPage.elementCombobox).toBeDisabled();
		await operateProcessesPage.versionCombobox.click();
		await expect(page.getByRole('option', {name: '1', exact: true})).toHaveCount(1);
		await expect(operateProcessesPage.instancesTable).toBeVisible();
	});

	test('should load a bookmarked process missing from the first 1,000 global definitions', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		const otherDefinitions = Array.from({length: 1000}, (_, index) =>
			createProcessDefinition({processDefinitionId: `other-${index}`, processDefinitionKey: `other-${index}`}),
		);
		network.use(
			http.post(apiEndpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
				const body = queryProcessDefinitionsRequestBodySchema.parse(await request.json());
				const filter = body.filter?.processDefinitionId;
				return HttpResponse.json(
					(typeof filter === 'string' ? filter : filter?.$eq) === 'unique'
						? createQueryProcessDefinitionsResponse({
								items: [
									createProcessDefinition({
										name: 'Unique Process',
										processDefinitionId: 'unique',
										processDefinitionKey: 'unique-1',
										version: 1,
									}),
								],
							})
						: isCursorForwardPagination(body.page) && body.page.after === 'global-next'
							? createQueryProcessDefinitionsResponse()
							: createQueryProcessDefinitionsResponse({
									items: otherDefinitions,
									page: {totalItems: 1001, hasMoreTotalItems: true, endCursor: 'global-next'},
								}),
				);
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operateProcessesPage.goto('?process=unique&version=1');
		await expect(operateProcessesPage.processCombobox).toHaveValue('Unique Process');
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();
		await expect(operateProcessesPage.diagramElement('task-1')).toBeAttached();
		expect(new URL(page.url()).searchParams.get('version')).toBe('1');
	});

	test('should preserve the primary list through selected-definition lookup failure and recovery', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		let lookupFailureStatus: 503 | 403 | undefined = 503;
		network.use(
			http.post(apiEndpoints.queryProcessDefinitions.getUrl(), async ({request}) => {
				const body = queryProcessDefinitionsRequestBodySchema.parse(await request.json());
				const filter = body.filter?.processDefinitionId;
				return (typeof filter === 'string' ? filter : filter?.$eq) === 'order-process' &&
					lookupFailureStatus !== undefined
					? new HttpResponse(null, {status: lookupFailureStatus})
					: HttpResponse.json(
							createQueryProcessDefinitionsResponse({
								items: [createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process'})],
							}),
						);
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
		await operateProcessesPage.goto('?process=order-process&version=1&elementId=task-1');
		await expect(operateProcessesPage.instancesTable).toBeVisible();
		await expect(operateProcessesPage.elementCombobox).toBeDisabled();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('task-1');
		await expect(operateProcessesPage.filtersPanel.getByRole('button', {name: 'Retry loading elements'})).toBeVisible();
		await expect(page.getByRole('status').getByText('Process could not be found')).toHaveCount(0);
		await expect(page).toHaveURL(/process=order-process/);

		lookupFailureStatus = undefined;
		await operateProcessesPage.filtersPanel.getByRole('button', {name: 'Retry loading elements'}).click();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('Review invoice');
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();

		lookupFailureStatus = 503;
		await page.getByRole('link', {name: 'Processes', exact: true}).click();
		await page.goBack();
		await expect(operateProcessesPage.filtersPanel.getByRole('button', {name: 'Retry loading elements'})).toBeVisible();
		await expect(operateProcessesPage.elementCombobox).toBeDisabled();
		await expect(operateProcessesPage.elementCombobox).toHaveValue('task-1');
		await expect(operateProcessesPage.instancesTable).toBeVisible();

		lookupFailureStatus = undefined;
		await operateProcessesPage.filtersPanel.getByRole('button', {name: 'Retry loading elements'}).click();
		await expect(operateProcessesPage.elementCombobox).toBeEnabled();

		lookupFailureStatus = 403;
		await page.getByRole('link', {name: 'Processes', exact: true}).click();
		await page.goBack();
		await expect(page.getByText('Missing permissions to view the Definition')).toBeVisible();
		await expect(operateProcessesPage.filtersPanel.getByRole('button', {name: 'Retry loading elements'})).toHaveCount(
			0,
		);
		await expect(operateProcessesPage.filtersPanel.getByRole('button', {name: 'Clear element filter'})).toBeVisible();
		await expect(operateProcessesPage.instancesTable).toBeVisible();
	});

	test('should render the reset filters button disabled by default', async ({operateProcessesPage}) => {
		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true');

		await expect(operateProcessesPage.resetFiltersButton).toBeDisabled();
	});

	test('should send modal variable conditions with other filters and keep them for the session', async ({
		page,
		operateProcessesPage,
	}) => {
		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true&businessId=eq_order-123');
		await operateProcessesPage.addOptionalFilter('Variables');
		await page.getByRole('textbox', {name: 'Name'}).fill('status');
		await page.getByRole('textbox', {name: 'Value'}).fill('"open"');
		await page.getByRole('button', {name: 'Add condition'}).click();

		const modal = operateProcessesPage.variableFilterModal;
		await expect(page).toHaveURL(/\/operate\/processes\/filters\/variables\?.*businessId=eq_order-123/);
		await modal.getByRole('button', {name: 'Add condition'}).click();
		await modal.getByRole('textbox', {name: 'Name'}).last().fill('region');
		await modal.getByRole('combobox', {name: 'Operator'}).last().click();
		await page.getByRole('option', {name: 'exists'}).click();
		const request = page.waitForRequest(
			(candidate) =>
				candidate.url().endsWith('/v2/process-instances/search') &&
				candidate.postDataJSON().filter?.variables?.length === 2,
		);
		await modal.getByRole('button', {name: 'Apply'}).click();

		expect((await request).postDataJSON().filter).toMatchObject({
			businessId: {$eq: 'order-123'},
			variables: [
				{name: 'status', value: {$eq: '"open"'}},
				{name: 'region', value: {$exists: true}},
			],
		});
		await expect(modal).toBeHidden();
		await expect(page).toHaveURL(/\/operate\/processes\?.*businessId=eq_order-123/);
		await expect(operateProcessesPage.variableConditionsList).toContainText('status equals "open"');
		await expect(operateProcessesPage.variableConditionsList).toContainText('region exists');

		await page.reload();

		await expect(operateProcessesPage.variableConditionsList).toContainText('region exists');

		await operateProcessesPage.removeOptionalFilter('Variables');

		await expect(operateProcessesPage.variableConditionsList).toBeHidden();
		await expect(page).toHaveURL(/businessId=eq_order-123/);
	});

	test('should list the matching process instances and link each one to its details page', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(...getProcessInstanceShellHandlers());
		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true');

		await expect(operateProcessesPage.instancesTable).toBeVisible();
		await expect(operateProcessesPage.instanceLink('1001')).toHaveAttribute('href', '/operate/processes/1001');
		await expect(operateProcessesPage.instanceLink('1002')).toHaveAttribute('href', '/operate/processes/1002');
		await operateProcessesPage.instanceLink('1001').click();
		await expect(page).toHaveURL('/operate/processes/1001/variables');
		await expect(page.getByRole('heading', {name: 'Operate Process Instance'})).toBeAttached();
		await expect(page.getByRole('cell', {name: '1001'})).toBeVisible();
	});

	test('should show operation states when filtering by a batch operation', async ({network, operateProcessesPage}) => {
		network.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1001', state: 'ACTIVE'})],
					}),
				),
			}),
		);

		await operateProcessesPage.goto('?batchOperationKey=2f5b1beb-cbeb-41c8-a2f0-4c0bcf76c4ee');

		await expect(operateProcessesPage.operationStateColumn).toBeVisible();
		await expect(operateProcessesPage.operationState('ACTIVE')).toBeVisible();
	});

	test('should expand only the failed instance and clear its detail when the batch filter is removed', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({processInstanceKey: '1001', state: 'FAILED', errorMessage: 'Timed out'}),
							createBatchOperationItem({processInstanceKey: '1002', state: 'COMPLETED'}),
						],
					}),
				),
			}),
		);
		await operateProcessesPage.goto('?batchOperationKey=2f5b1beb-cbeb-41c8-a2f0-4c0bcf76c4ee');

		await expect(operateProcessesPage.operationState('FAILED')).toBeVisible();
		await expect(operateProcessesPage.operationState('COMPLETED')).toBeVisible();
		await expect(page.getByText('Timed out')).not.toBeVisible();
		await expect(page.getByRole('button', {name: 'Show failure details for instance 1002'})).toHaveCount(0);
		await page.getByRole('button', {name: 'Show failure details for instance 1001'}).click();
		await expect(page.getByText('Timed out')).toBeVisible();

		await operateProcessesPage.resetFiltersButton.click();

		await expect(operateProcessesPage.operationStateColumn).toHaveCount(0);
		await expect(page.getByText('Timed out')).toHaveCount(0);
	});

	test('should render forbidden process-instance content when the instance request returns 403', async ({
		network,
		page,
	}) => {
		network.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403}), {status: 403}),
			}),
		);

		await page.goto('/operate/processes/1001');

		await expect(page).toHaveURL('/operate/processes/1001');
		await expect(page.getByText('403 - You do not have permission to view this information')).toBeVisible({
			timeout: 15000,
		});
		await expect(page.getByText('Contact your administrator to get access.')).toBeVisible();
		await expect(page.getByRole('link', {name: 'Learn more about permissions'})).toHaveAttribute(
			'href',
			'https://docs.camunda.io/docs/self-managed/operate-deployment/operate-authentication/#resource-based-permissions',
		);
	});

	test('should show the incident count fetched from the incidents endpoint', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json({
					items: [],
					page: {totalItems: 4, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			}),
			...getProcessInstanceShellHandlers({
				processInstance: createProcessInstance({
					processInstanceKey: '1001',
					processDefinitionName: 'Order Process',
					hasIncident: true,
				}),
			}),
		);

		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true');
		await operateProcessesPage.instanceLink('1001').click();

		await expect(page).toHaveURL('/operate/processes/1001/incidents');
		await expect(page.getByText('4 incidents')).toBeVisible();
	});

	test('should redirect unknown process-instance child paths to the default tab while preserving search params', async ({
		network,
		page,
	}) => {
		network.use(...getProcessInstanceShellHandlers());

		await page.goto('/operate/processes/1001/custom-tab?elementId=call-activity&isPlaceholder=true');

		await expect(page).toHaveURL('/operate/processes/1001/details?elementId=call-activity&isPlaceholder=true');
	});

	test('should show call-hierarchy overflow in a More menu and keep the current process breadcrumb', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			...getProcessInstanceShellHandlers({
				callHierarchy: [
					createCallHierarchy({processInstanceKey: '10', processDefinitionName: 'Root'}),
					createCallHierarchy({processInstanceKey: '11', processDefinitionName: 'Step 1'}),
					createCallHierarchy({processInstanceKey: '12', processDefinitionName: 'Step 2'}),
					createCallHierarchy({processInstanceKey: '13', processDefinitionName: 'Step 3'}),
					createCallHierarchy({processInstanceKey: '14', processDefinitionName: 'Step 4'}),
					createCallHierarchy({processInstanceKey: '15', processDefinitionName: 'Step 5'}),
					createCallHierarchy({processInstanceKey: '1001', processDefinitionName: 'Order Process'}),
				],
			}),
		);

		await operateProcessesPage.goto('?active=true&suspended=true&incidents=true');
		await operateProcessesPage.instanceLink('1001').click();

		await expect(page.getByRole('treeitem', {name: 'Order Process', selected: true})).toBeVisible();
		await page.getByRole('button', {name: 'More'}).click();
		await expect(page.getByRole('menuitem', {name: 'Step 2'})).toBeVisible();
		await expect(page.getByLabel('Breadcrumb').getByText('Order Process')).toBeVisible();
	});

	test('should preserve search params when redirecting from process-instance shell to the default tab', async ({
		network,
		page,
	}) => {
		network.use(...getProcessInstanceShellHandlers());

		await page.goto('/operate/processes/1001?elementId=call-activity&isPlaceholder=true&customHint=focus#diagram');

		await expect(page).toHaveURL(/\/operate\/processes\/1001\/details\?/);
		const {searchParams, hash} = new URL(page.url());
		expect(searchParams.get('elementId')).toBe('call-activity');
		expect(searchParams.get('isPlaceholder')).toBe('true');
		expect(searchParams.get('customHint')).toBe('focus');
		expect(hash).toBe('#diagram');
		await expect(page.getByRole('heading', {name: 'Operate Process Instance'})).toBeAttached();
	});

	test('should open legacy process instance bookmarks', async ({network, page}) => {
		network.use(...getProcessInstanceShellHandlers());

		for (const path of ['/operate/instances/1001', '/operate/processes/1001']) {
			await page.goto(`${path}?flowNodeId=1e3&tenantId=1.00#diagram`);

			await expect(page).toHaveURL(/\/operate\/processes\/1001\/details\?/);
			const {searchParams, hash} = new URL(page.url());
			expect(searchParams.get('elementId')).toBe(JSON.stringify('1e3'));
			expect(searchParams.get('tenantId')).toBe(JSON.stringify('1.00'));
			expect(searchParams.get('flowNodeId')).toBeNull();
			expect(hash).toBe('#diagram');
		}
	});

	test('should open legacy process list bookmarks', async ({network, page, operateProcessesPage}) => {
		network.use(
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		for (const path of ['/operate/processes', '/operate/instances']) {
			const request = page.waitForRequest(
				(candidate) =>
					candidate.method() === 'POST' &&
					candidate.url().endsWith('/v2/process-instances/search') &&
					candidate.postDataJSON().filter?.processInstanceKey?.$in?.includes('1001'),
			);
			await page.goto(
				`${path}?processDefinitionId=order-process&processDefinitionVersion=1&ids=1001&retriesLeft=true&operationId=batch-1`,
			);

			await expect(page).toHaveURL(
				(url) => url.pathname.endsWith('/operate/processes') && !url.searchParams.has('ids'),
			);
			const {searchParams} = new URL(page.url());
			expect(searchParams.get('process')).toBe('order-process');
			expect(searchParams.get('version')).toBe('1');
			expect(searchParams.get('retriesLeft')).toBeNull();
			expect(searchParams.get('operationId')).toBeNull();
			await expect(operateProcessesPage.processCombobox).toHaveValue('Order Process');
			expect((await request).postDataJSON().filter).toMatchObject({
				processInstanceKey: {$in: ['1001']},
				batchOperationKey: {$eq: 'batch-1'},
				hasRetriesLeft: true,
			});
		}
	});

	test('should preserve raw filter values and current-name precedence in bookmarks', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({name: 'Order Process', processDefinitionId: '1e3', tenantId: '1.00'})],
					}),
				),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		for (const path of ['/operate/processes', '/operate/instances']) {
			const request = page.waitForRequest(
				(candidate) =>
					candidate.method() === 'POST' &&
					candidate.url().endsWith('/v2/process-instances/search') &&
					candidate.postDataJSON().filter?.processDefinitionId?.$eq === '1e3',
			);
			await page.goto(
				`${path}?active=true&suspended=true&incidents=true&process=1e3&processDefinitionId=old&version=all&processDefinitionVersion=2&tenant=old&tenantId=1.00&retriesLeft=true&hasRetriesLeft=false#diagram`,
			);

			await expect(operateProcessesPage.processCombobox).toHaveValue('Order Process');
			await expect(page).toHaveURL(
				(url) =>
					url.pathname.endsWith('/operate/processes') &&
					!['tenant', 'processDefinitionId', 'processDefinitionVersion', 'version', 'retriesLeft'].some((key) =>
						url.searchParams.has(key),
					),
			);
			const {searchParams, hash} = new URL(page.url());
			expect(searchParams.get('process')).toBe(JSON.stringify('1e3'));
			expect(searchParams.get('tenantId')).toBe(JSON.stringify('1.00'));
			expect(searchParams.has('processDefinitionId')).toBe(false);
			expect(searchParams.has('processDefinitionVersion')).toBe(false);
			expect(searchParams.has('version')).toBe(false);
			expect(searchParams.get('hasRetriesLeft')).not.toBe('true');
			expect(searchParams.has('retriesLeft')).toBe(false);
			expect(hash).toBe('#diagram');
			const filter = (await request).postDataJSON().filter;
			expect(filter).toMatchObject({
				processDefinitionId: {$eq: '1e3'},
				tenantId: {$eq: '1.00'},
			});
			expect(filter).not.toHaveProperty('hasRetriesLeft');
			expect(filter).not.toHaveProperty('processDefinitionVersion');
		}
	});

	test('should not request wait states and should open the variables tab when the flag is off', async ({
		network,
		page,
	}) => {
		network.use(
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(
					createSystemConfiguration({
						components: {active: ['operate']},
						deployment: {
							isMultiTenancyEnabled: false,
							isTenantsApiEnabled: false,
							isWaitStatesEnabled: false,
							maxRequestSize: 0,
						},
					}),
				),
			}),
		);
		const statisticsRequests: string[] = [];
		page.on('request', (request) => {
			if (request.url().endsWith('/statistics/wait-states')) {
				statisticsRequests.push(request.url());
			}
		});
		network.use(
			...getProcessInstanceShellHandlers({
				processInstance: createProcessInstance({
					processInstanceKey: '1001',
					processDefinitionId: 'order-process',
					processDefinitionName: 'Order Process',
					hasIncident: false,
				}),
			}),
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({items: [{elementId: 'order-process', waitingCount: 1}]}),
				),
			}),
		);

		await page.goto('/operate/processes/1001');

		await expect(page).toHaveURL('/operate/processes/1001/variables');
		await expect(page.getByText('Waiting', {exact: true})).toHaveCount(0);
		expect(statisticsRequests).toHaveLength(0);
	});

	test('should recover waiting statistics before choosing the default tab', async ({
		network,
		page,
		operateProcessesPage,
	}) => {
		network.use(
			...getProcessInstanceShellHandlers({
				processInstance: createProcessInstance({
					processInstanceKey: '1001',
					processDefinitionId: 'order-process',
					processDefinitionName: 'Order Process',
					hasIncident: false,
				}),
			}),
		);

		for (const isCached of [false, true]) {
			network.use(
				mockGetProcessInstanceWaitStateStatisticsEndpoint({
					successResponse: HttpResponse.json(createProblemDetails({status: 503}), {status: 503}),
				}),
			);
			if (isCached) {
				await page.getByRole('link', {name: 'Processes', exact: true}).click();
				await operateProcessesPage.instanceLink('1001').click();
			} else {
				await page.goto('/operate/processes/1001');
			}
			await expect(page.getByRole('heading', {name: 'Something went wrong'})).toBeVisible({timeout: 15000});
			await expect(page).toHaveURL('/operate/processes/1001');
			await expect(page.getByText('Waiting', {exact: true})).toHaveCount(0);
			network.use(
				mockGetProcessInstanceWaitStateStatisticsEndpoint({
					successResponse: HttpResponse.json(
						createPaginatedResponse({items: [{elementId: 'order-process', waitingCount: 1}]}),
					),
				}),
			);
			await page.getByRole('button', {name: 'Try again'}).click();
			await expect(page).toHaveURL('/operate/processes/1001/details');
			await expect(page.getByText('Waiting', {exact: true})).toBeVisible();
		}
	});

	test('should hide start, end and called instances columns on reduced layouts', async ({network, page}) => {
		await page.setViewportSize({width: 1000, height: 900});
		network.use(
			...getProcessInstanceShellHandlers({
				processInstance: createProcessInstance({
					processInstanceKey: '1001',
					processDefinitionName: 'Order Process',
					endDate: '2026-01-15T12:00:00.000Z',
					hasIncident: false,
				}),
			}),
		);

		await page.goto('/operate/processes/1001');

		await expect(page).toHaveURL('/operate/processes/1001/variables');
		await expect(page.getByRole('columnheader', {name: 'Start Date'})).toHaveCount(0);
		await expect(page.getByRole('columnheader', {name: 'End Date'})).toHaveCount(0);
		await expect(page.getByRole('columnheader', {name: 'Called Instances'})).toHaveCount(0);
	});

	test('should apply a lowercase sort order from a legacy URL', async ({network, page, operateProcessesPage}) => {
		network.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.looseObject({
					sort: z.tuple([z.strictObject({field: z.literal('processDefinitionName'), order: z.literal('ASC')})]),
				}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '2001', processDefinitionName: 'Order Process'})],
					}),
				),
				failureResponse: HttpResponse.json(createQueryProcessInstancesResponse()),
			}),
		);

		await operateProcessesPage.goto('?active=true&incidents=true&sort=processDefinitionName%2Basc');

		await expect(page.getByRole('link', {name: 'View instance 2001', exact: true})).toBeVisible();
	});
});
