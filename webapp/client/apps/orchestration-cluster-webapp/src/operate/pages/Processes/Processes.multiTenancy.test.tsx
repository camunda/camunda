/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect} from 'vitest';
import {HttpResponse} from 'msw';
import {userEvent} from 'vitest/browser';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockCurrentUserEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {ProcessesHarness} from './ProcessesHarness';

const LATEST_PROCESS_DEFINITIONS = HttpResponse.json(
	createQueryProcessDefinitionsResponse({
		items: [
			createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 2}),
			createProcessDefinition({
				name: 'Order Process',
				processDefinitionId: 'order-process',
				processDefinitionKey: 'tenant-a-order-process',
				version: 3,
				tenantId: '<tenant-A>',
			}),
		],
	}),
);

const PROCESS_DEFINITIONS = HttpResponse.json(
	createQueryProcessDefinitionsResponse({
		items: [
			createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 2}),
			createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 1}),
		],
	}),
);

function renderProcessesPage(searchParams?: Record<string, string>) {
	const query = searchParams ? `?${new URLSearchParams(searchParams).toString()}` : '';
	return renderWithRouter(ProcessesHarness, {
		path: '/operate-carbon/processes',
		initialEntry: `/operate-carbon/processes${query}`,
	});
}

const CURRENT_USER = HttpResponse.json(
	createCurrentUser({
		tenants: [
			{tenantId: '<default>', name: 'Default Tenant', description: null},
			{tenantId: '<tenant-A>', name: 'Tenant A', description: null},
		],
	}),
);

const EMPTY_PROCESS_INSTANCES = HttpResponse.json(createQueryProcessInstancesResponse());

const TENANT_A_SCOPED_REQUEST_SCHEMA = z.strictObject({
	page: z.strictObject({limit: z.literal(1000)}),
	filter: z.strictObject({isLatestVersion: z.literal(true), tenantId: z.literal('<tenant-A>')}),
});
const UNSCOPED_REQUEST_SCHEMA = z.strictObject({
	page: z.strictObject({limit: z.literal(1000)}),
	filter: z.strictObject({isLatestVersion: z.literal(true)}),
});
const FAILURE_RESPONSE = new HttpResponse(null, {status: 400});

describe('Multi tenancy', () => {
	beforeEach(() => {
		sessionStorage.setItem(
			'clientConfig',
			JSON.stringify(
				createSystemConfiguration({
					deployment: {
						isMultiTenancyEnabled: true,
						isTenantsApiEnabled: true,
						isWaitStatesEnabled: true,
						maxRequestSize: 0,
					},
				}),
			),
		);
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	it('should hide the tenant filter when multi tenancy is not enabled', async ({worker}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderProcessesPage();

		await expect.element(screen.getByRole('button', {name: 'More Filters'})).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).not.toBeInTheDocument();
	});

	it('should load the tenant value from the URL', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),

			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({tenantId: '<tenant-A>'});

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toMatchTextContent('Tenant A');
	});

	it('should set the tenant to the URL on change', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),

			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage();
		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;

		await screen.getByRole('combobox', {name: 'Select a tenant'}).click();
		await screen.getByRole('option', {name: 'All tenants'}).click();

		await expect.poll(() => getSearch().tenantId).toBe('all');
	});

	it('should clear the process and version filters when the tenant changes', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),

			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderProcessesPage({
			process: 'order-process',
			version: '2',
			tenantId: '<default>',
		});
		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;

		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toHaveValue('Order Process');

		await screen.getByRole('combobox', {name: 'Select a tenant'}).click();
		await screen.getByRole('option', {name: 'Tenant A'}).click();

		await expect.poll(() => getSearch()).toEqual({tenantId: '<tenant-A>'});
	});

	it('should scope the process-definitions request to the selected tenant', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				schema: TENANT_A_SCOPED_REQUEST_SCHEMA,
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({name: 'Order Process', tenantId: '<tenant-A>'})],
					}),
				),
				failureResponse: FAILURE_RESPONSE,
			}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({tenantId: '<tenant-A>'});

		await screen.getByRole('combobox', {name: 'Name'}).click();
		await expect.element(screen.getByRole('option', {name: 'Order Process'})).toBeVisible();
	});

	it('should keep the tenant and incident hash through navigation history and scope the instance query', async ({
		worker,
	}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({
					filter: z.object({
						tenantId: z.object({$eq: z.literal('<tenant-A>')}),
						errorMessage: z.object({$in: z.tuple([z.literal('Connection timeout')])}),
						incidentErrorHashCode: z.object({$eq: z.literal(-481)}),
					}),
				}),
				successResponse: EMPTY_PROCESS_INSTANCES,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({
				schema: TENANT_A_SCOPED_REQUEST_SCHEMA,
				successResponse: PROCESS_DEFINITIONS,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({
			tenantId: '<tenant-A>',
			errorMessage: 'Connection timeout',
			incidentErrorHashCode: '-481',
			active: 'false',
			suspended: 'false',
		});

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toMatchTextContent('Tenant A');
		await expect.element(screen.getByRole('button', {name: 'More Filters'})).toBeVisible();
		await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
		const currentHash = () => (screen.router.state.location.search as Record<string, unknown>).incidentErrorHashCode;
		await expect.poll(currentHash).toBe(-481);

		screen.router.history.push(
			'/operate-carbon/processes?tenantId=%3Ctenant-A%3E&active=false&incidents=false&suspended=false',
		);
		await expect.poll(currentHash).toBeUndefined();
		screen.router.history.back();
		await expect.poll(currentHash).toBe(-481);
		screen.router.history.forward();
		await expect.poll(currentHash).toBeUndefined();
	});

	it.for([
		{version: '1', tenantId: '<default>'},
		{version: '2', tenantId: '<tenant-A>'},
	])(
		'should show the diagram for version $version when only $tenantId has it across all tenants',
		async ({version}, {worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({
					successResponse: HttpResponse.json(
						createQueryProcessDefinitionsResponse({
							items: [
								createProcessDefinition({
									name: 'Order Process',
									processDefinitionId: 'order-process',
									processDefinitionKey: '1',
									tenantId: '<tenant-A>',
									version: 2,
								}),
								createProcessDefinition({
									name: 'Order Process',
									processDefinitionId: 'order-process',
									processDefinitionKey: '2',
									tenantId: '<default>',
									version: 1,
								}),
							],
						}),
					),
				}),
				mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
				mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
				mockGetProcessDefinitionStatisticsEndpoint({
					successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
				}),
			);

			const screen = await renderProcessesPage({tenantId: 'all', process: 'order-process', version});

			await expect.element(screen.getByRole('combobox', {name: 'Element'})).toBeEnabled();
			await expect
				.element(screen.getByText('Process "Order Process" exists in more than one Tenant'))
				.not.toBeInTheDocument();
		},
	);

	it.for<{selection: string; otherTenantVersion: number; search: Record<string, string>}>([
		{selection: 'the selected version exists', otherTenantVersion: 1, search: {version: '1'}},
		{
			selection: 'all versions are selected and the process exists',
			otherTenantVersion: 2,
			search: {},
		},
	])(
		'should not show the diagram when $selection in more than one tenant',
		async ({otherTenantVersion, search}, {worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({
					successResponse: HttpResponse.json(
						createQueryProcessDefinitionsResponse({
							items: [
								createProcessDefinition({
									name: 'Order Process',
									processDefinitionId: 'order-process',
									processDefinitionKey: '1',
									tenantId: '<tenant-A>',
									version: otherTenantVersion,
								}),
								createProcessDefinition({
									name: 'Order Process',
									processDefinitionId: 'order-process',
									processDefinitionKey: '2',
									tenantId: '<default>',
									version: 1,
								}),
							],
						}),
					),
				}),
				mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			);

			const screen = await renderProcessesPage({tenantId: 'all', process: 'order-process', ...search});

			await expect.element(screen.getByText('Process "Order Process" exists in more than one Tenant')).toBeVisible();
			await expect.element(screen.getByRole('combobox', {name: 'Element'})).toBeDisabled();
		},
	);

	it('should not scope the process-definitions request when "all tenants" is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				schema: UNSCOPED_REQUEST_SCHEMA,
				successResponse: LATEST_PROCESS_DEFINITIONS,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({tenantId: 'all'});

		await screen.getByRole('combobox', {name: 'Name'}).click();
		await expect.element(screen.getByRole('option', {name: 'Order Process - Default Tenant'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Order Process - Tenant A'})).toBeVisible();
	});

	it('should select the tenant and its latest version with a process from all tenants', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: LATEST_PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderProcessesPage({tenantId: 'all'});
		await screen.getByRole('combobox', {name: 'Name'}).fill('Order Process - Tenant A');
		await userEvent.keyboard('{Enter}');

		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;
		await expect.poll(getSearch).toMatchObject({tenantId: '<tenant-A>', process: 'order-process', version: 3});
	});

	it('should show the tenant of the bookmarked version with all tenants and switch to another tenant', async ({
		worker,
	}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: LATEST_PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderProcessesPage({tenantId: 'all', process: 'order-process', version: '3'});
		const nameCombobox = screen.getByRole('combobox', {name: 'Name'});

		await expect.element(nameCombobox).toHaveValue('Order Process - Tenant A');

		await nameCombobox.fill('Order Process - Default Tenant');
		await userEvent.keyboard('{Enter}');

		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;
		await expect.poll(getSearch).toMatchObject({tenantId: '<default>', process: 'order-process', version: 2});
	});

	it('should disable the process name until a tenant is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: LATEST_PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage();

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toBeDisabled();
	});
});
