/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Suspense} from 'react';
import {afterEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {useSearch} from '@tanstack/react-router';
import {HttpResponse} from 'msw';
import {Form} from 'react-final-form';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {mockCurrentUserEndpoint, mockQueryDecisionDefinitionsEndpoint} from '#/shared-test-modules/mock-handlers';
import {
	createDecisionDefinition,
	createQueryDecisionDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/decision-definitions';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {validateDecisionsSearch} from '../decisionsSearch';
import {DecisionFilters} from './DecisionFilters';

const PATH = '/operate/decisions';

const Harness = () => {
	const search = validateDecisionsSearch(useSearch({strict: false}));
	return (
		<Suspense fallback={null}>
			<DecisionFilters
				decisionDefinitionId={search.decisionDefinitionId}
				decisionDefinitionVersion={search.decisionDefinitionVersion}
				tenantId={search.tenantId}
				evaluated={search.evaluated}
				failed={search.failed}
			/>
		</Suspense>
	);
};

const TenantHarness = () => <Form onSubmit={() => {}}>{() => <Harness />}</Form>;

function mockDefinitions(items: ReturnType<typeof createDecisionDefinition>[]) {
	return mockQueryDecisionDefinitionsEndpoint({
		successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse({items})),
	});
}

const MULTI_TENANCY_CONFIG = createSystemConfiguration({
	deployment: {isMultiTenancyEnabled: true, isTenantsApiEnabled: true, isWaitStatesEnabled: true, maxRequestSize: 0},
});
const TENANTS = [
	{tenantId: 'tenant-a', name: 'Tenant A', description: null},
	{tenantId: 'tenant-b', name: 'Tenant B', description: null},
];

const INVOICE_V1 = createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice', version: 1});
const INVOICE_V2 = createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice', version: 2});
const INVOICE_V3 = createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice', version: 3});

describe('<DecisionFilters /> (design system)', () => {
	it.beforeEach(({worker}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(mockDefinitions([INVOICE_V1, INVOICE_V2]));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	it('should show the decision name as the combobox label and the id when no name exists', async ({worker}) => {
		worker.use(
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'unnamed', name: undefined, version: 1}),
				INVOICE_V1,
			]),
		);
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByLabelText('Name'));

		await expect.element(screen.getByRole('option', {name: 'Invoice'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'unnamed'})).toBeVisible();
	});

	it('should label a renamed decision with its newest name', async ({worker}) => {
		worker.use(
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice renamed', version: 2}),
				createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice original', version: 1}),
			]),
		);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice`,
		});

		await userEvent.click(screen.getByLabelText('Name'));

		await expect.element(screen.getByRole('option', {name: 'Invoice renamed'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Invoice original'})).not.toBeInTheDocument();
	});

	it('should preselect the version of a decision that has a single version', async ({worker}) => {
		worker.use(mockDefinitions([INVOICE_V2]));
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice`,
		});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('2');
	});

	it('should keep all versions selected for a decision that has several versions', async () => {
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice`,
		});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('All versions');
	});

	it('should keep all versions selected for a decision that exists in several tenants', async ({worker}) => {
		worker.use(
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice', version: 1, tenantId: 'tenant-a'}),
				createDecisionDefinition({decisionDefinitionId: 'invoice', name: 'Invoice', version: 1, tenantId: 'tenant-b'}),
			]),
		);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice`,
		});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('All versions');
	});

	it('should keep all versions selected when navigating back to a single-version decision', async ({worker}) => {
		worker.use(
			mockDefinitions([
				INVOICE_V2,
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 1}),
			]),
		);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice`,
		});
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('2');

		await userEvent.click(screen.getByLabelText('Version'));
		await userEvent.click(screen.getByRole('option', {name: 'All versions'}));
		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order'}));
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('1');
		screen.router.history.back();

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('All versions');
	});

	it('should write the selected decision to the URL', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await expect.element(screen.getByText('Select a decision first to choose a version', {exact: true})).toBeVisible();

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Invoice'}));

		await expect.poll(() => screen.router.state.location.search).toMatchObject({decisionDefinitionId: 'invoice'});
		await expect
			.element(screen.getByText('Select a decision first to choose a version', {exact: true}))
			.not.toBeInTheDocument();
	});

	it('should clear the selected name when navigating back', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});
		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Invoice'}));
		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Invoice');

		screen.router.history.back();

		await expect.element(screen.getByLabelText('Name')).not.toHaveTextContent('Invoice');
	});

	it('should select the latest version when a different decision is selected', async ({worker}) => {
		worker.use(
			mockDefinitions([
				INVOICE_V1,
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 3}),
			]),
		);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice&decisionDefinitionVersion=1`,
		});

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order'}));

		await expect
			.poll(() => screen.router.state.location.search)
			.toMatchObject({decisionDefinitionId: 'order', decisionDefinitionVersion: 3});
	});

	it('should select the version of the chosen tenant entry when tenants have different latest versions', async ({
		worker,
	}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(MULTI_TENANCY_CONFIG));
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser({tenants: TENANTS}))}),
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 3, tenantId: 'tenant-a'}),
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 5, tenantId: 'tenant-b'}),
			]),
		);
		const screen = await renderWithRouter(TenantHarness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order - Tenant B'}));

		await expect
			.poll(() => screen.router.state.location.search)
			.toEqual({decisionDefinitionId: 'order', decisionDefinitionVersion: 5, tenantId: 'tenant-b'});
	});

	it('should show a bookmarked unscoped decision name as the selected value without listing it as an option', async ({
		worker,
	}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(MULTI_TENANCY_CONFIG));
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser({tenants: TENANTS}))}),
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 3, tenantId: 'tenant-a'}),
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 5, tenantId: 'tenant-b'}),
			]),
		);
		const screen = await renderWithRouter(TenantHarness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=order&tenantId=all`,
		});

		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Order');

		await userEvent.click(screen.getByLabelText('Name'));

		await expect.element(screen.getByRole('option', {name: 'Order - Tenant A'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Order - Tenant B'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Order'})).not.toBeInTheDocument();
	});

	it('should switch to the version of the chosen tenant entry when the URL has no tenant', async ({worker}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(MULTI_TENANCY_CONFIG));
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser({tenants: TENANTS}))}),
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 3, tenantId: 'tenant-a'}),
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 5, tenantId: 'tenant-b'}),
			]),
		);
		const screen = await renderWithRouter(TenantHarness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=order&decisionDefinitionVersion=3`,
		});

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order - Tenant B'}));

		await expect
			.poll(() => screen.router.state.location.search)
			.toMatchObject({decisionDefinitionId: 'order', decisionDefinitionVersion: 5, tenantId: 'tenant-b'});
	});

	it('should clear both the decision and the version when the unscoped fallback entry is deselected', async ({
		worker,
	}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(MULTI_TENANCY_CONFIG));
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser({tenants: TENANTS}))}),
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 3, tenantId: 'tenant-a'}),
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 5, tenantId: 'tenant-b'}),
			]),
		);
		const screen = await renderWithRouter(TenantHarness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=order&decisionDefinitionVersion=3&tenantId=all`,
		});

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'order', exact: true}));

		await expect.poll(() => screen.router.state.location.search).toEqual({tenantId: 'all'});
	});

	it('should not add the tenant to the URL or the label when multi tenancy is disabled', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Invoice', exact: true}));

		await expect.poll(() => screen.router.state.location.search).toMatchObject({decisionDefinitionId: 'invoice'});
		expect(screen.router.state.location.search).not.toHaveProperty('tenantId');
	});

	it('should list one labelled entry per tenant with all tenants and plain names with a selected tenant', async ({
		worker,
	}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(MULTI_TENANCY_CONFIG));
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser({tenants: TENANTS}))}),
			mockDefinitions([
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 3, tenantId: 'tenant-a'}),
				createDecisionDefinition({decisionDefinitionId: 'order', name: 'Order', version: 5, tenantId: 'tenant-b'}),
			]),
		);
		const allTenants = await renderWithRouter(TenantHarness, {path: PATH, initialEntry: `${PATH}?tenantId=all`});

		await userEvent.click(allTenants.getByLabelText('Name'));

		await expect.element(allTenants.getByRole('option', {name: 'Order - Tenant A'})).toBeVisible();
		await expect.element(allTenants.getByRole('option', {name: 'Order - Tenant B'})).toBeVisible();
		await expect.element(allTenants.getByRole('option', {name: 'Order', exact: true})).not.toBeInTheDocument();
	});

	it('should list versions newest first, including a selected version missing from the loaded definitions', async ({
		worker,
	}) => {
		worker.use(mockDefinitions([INVOICE_V1, INVOICE_V3]));
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice&decisionDefinitionVersion=7`,
		});

		await expect.element(screen.getByLabelText('Version')).toBeEnabled();
		await userEvent.click(screen.getByLabelText('Version'));

		await expect.element(screen.getByRole('option')).toHaveLength(4);
		await expect.element(screen.getByRole('option').nth(0)).toHaveTextContent('All versions');
		await expect.element(screen.getByRole('option').nth(1)).toHaveTextContent('7');
		await expect.element(screen.getByRole('option').nth(2)).toHaveTextContent('3');
		await expect.element(screen.getByRole('option').nth(3)).toHaveTextContent('1');
	});

	it('should remove the version from the URL when all versions are selected', async () => {
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?decisionDefinitionId=invoice&decisionDefinitionVersion=2`,
		});

		await expect.element(screen.getByLabelText('Version')).toBeEnabled();
		await userEvent.click(screen.getByLabelText('Version'));
		await userEvent.click(screen.getByRole('option', {name: 'All versions'}));

		await expect.poll(() => screen.router.state.location.search).toMatchObject({decisionDefinitionId: 'invoice'});
	});

	it('should write both instance state checkboxes to the URL', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?evaluated=true&failed=true`});

		await userEvent.click(screen.getByLabelText('Evaluated'));
		await expect.poll(() => screen.router.state.location.search).toMatchObject({evaluated: false});

		await userEvent.click(screen.getByLabelText('Failed'));
		await expect.poll(() => screen.router.state.location.search).toMatchObject({evaluated: false, failed: false});
	});
});
