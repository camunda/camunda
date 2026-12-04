/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Suspense} from 'react';
import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {useSearch} from '@tanstack/react-router';
import {HttpResponse} from 'msw';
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
import {processesSearchSchema} from '../processesFilter';
import {Processes} from './Processes';

const PATH = '/operate/processes';

const Harness = () => {
	const search = processesSearchSchema.parse(useSearch({strict: false}));
	return (
		<div style={{height: '100vh'}}>
			<Suspense fallback={null}>
				<Processes search={search} />
			</Suspense>
		</div>
	);
};

function renderProcessesPage(searchParams?: Record<string, string>) {
	const query = searchParams ? `?${new URLSearchParams(searchParams).toString()}` : '';
	return renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}${query}`});
}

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

const CURRENT_USER = HttpResponse.json(
	createCurrentUser({
		tenants: [
			{tenantId: '<default>', name: 'Default Tenant', description: null},
			{tenantId: '<tenant-A>', name: 'Tenant A', description: null},
		],
	}),
);

const EMPTY_PROCESS_INSTANCES = HttpResponse.json(createQueryProcessInstancesResponse());

describe('<Processes /> multi tenancy (design system)', () => {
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

		await expect.element(screen.getByLabelText('Name')).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).not.toBeInTheDocument();
	});

	it('should load the tenant value from the URL', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({tenantId: '<tenant-A>'});

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toHaveTextContent('Tenant A');
	});

	it('should set the tenant to the URL on change', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage();

		await userEvent.click(screen.getByRole('combobox', {name: 'Select a tenant'}));
		await userEvent.click(screen.getByRole('option', {name: 'All tenants'}));

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toHaveTextContent('All tenants');
		await expect.element(screen.getByLabelText('Name')).toBeEnabled();
	});

	it('should clear the process and version filters when the tenant changes', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 2}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								processDefinitionKey: 'tenant-a-order-process',
								version: 2,
								tenantId: '<tenant-A>',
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

		const screen = await renderProcessesPage({process: 'order-process', version: '2', tenantId: '<default>'});

		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Order Process');

		await userEvent.click(screen.getByRole('combobox', {name: 'Select a tenant'}));
		await userEvent.click(screen.getByRole('option', {name: 'Tenant A'}));

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toHaveTextContent('Tenant A');
		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Search by process name');
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('Select a process version');
	});

	it('should remove the error message filter', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({
			tenantId: '<tenant-A>',
			errorMessage: 'Connection timeout',
			incidentErrorHashCode: '-481',
			active: 'true',
		});
		const errorMessage = screen.getByRole('textbox', {name: 'Error message'});
		await expect.element(errorMessage).toHaveValue('Connection timeout');

		await userEvent.click(screen.getByRole('button', {name: 'Remove filter: Error message'}));
		await expect.element(errorMessage).not.toBeInTheDocument();
	});

	const definitionsInTwoTenants = (tenantAVersion: number) =>
		HttpResponse.json(
			createQueryProcessDefinitionsResponse({
				items: [
					createProcessDefinition({
						name: 'Order Process',
						processDefinitionId: 'order-process',
						processDefinitionKey: '1',
						tenantId: '<tenant-A>',
						version: tenantAVersion,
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
		);

	it('should show the diagram for a version that only one tenant has across all tenants', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: definitionsInTwoTenants(2)}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderProcessesPage({tenantId: 'all', process: 'order-process', version: '2'});

		await expect.element(screen.getByText('Review invoice')).toBeVisible();
		await expect
			.element(screen.getByText('Process "Order Process" exists in more than one tenant'))
			.not.toBeInTheDocument();
	});

	it.for<{selection: string; tenantAVersion: number; search: Record<string, string>}>([
		{selection: 'the selected version exists', tenantAVersion: 1, search: {version: '1'}},
		{selection: 'all versions are selected and the process exists', tenantAVersion: 2, search: {}},
	])(
		'should not show the diagram when $selection in more than one tenant',
		async ({tenantAVersion, search}, {worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: definitionsInTwoTenants(tenantAVersion)}),
				mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			);

			const screen = await renderProcessesPage({tenantId: 'all', process: 'order-process', ...search});

			await expect.element(screen.getByText('Process "Order Process" exists in more than one tenant')).toBeVisible();
			await expect.element(screen.getByLabelText('Element')).toBeDisabled();
		},
	);

	it('should list the processes of every tenant when "all tenants" is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: LATEST_PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage({tenantId: 'all'});

		await userEvent.click(screen.getByLabelText('Name'));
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
		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order Process - Tenant A'}));

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toHaveTextContent('Tenant A');
		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Order Process');
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('3');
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

		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Order Process - Tenant A');

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order Process - Default Tenant'}));

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toHaveTextContent('Default Tenant');
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('2');
	});

	it('should disable the process name until a tenant is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: LATEST_PROCESS_DEFINITIONS}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderProcessesPage();

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toBeVisible();
		await expect.element(screen.getByLabelText('Name')).toBeDisabled();
	});
});
