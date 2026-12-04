/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect} from 'vitest';
import {HttpResponse} from 'msw';
import {useSearch} from '@tanstack/react-router';
import {z} from 'zod';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockCurrentUserEndpoint,
	mockGetDecisionDefinitionXmlEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryDecisionInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {
	createDecisionDefinition,
	createQueryDecisionDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/decision-definitions';
import {DMN_XML} from '#/shared-test-modules/api-mocks/decision-definition-xmls';
import {createQueryDecisionInstancesResponse} from '#/shared-test-modules/api-mocks/decision-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {Decisions} from './Decisions';
import {validateDecisionsSearch} from '../decisionsSearch';

const DECISION_DEFINITIONS = HttpResponse.json(
	createQueryDecisionDefinitionsResponse({
		items: [createDecisionDefinition({name: 'Invoice Approval', decisionDefinitionId: 'invoice-approval', version: 1})],
	}),
);

const TWO_TENANT_DEFINITIONS = HttpResponse.json(
	createQueryDecisionDefinitionsResponse({
		items: [
			createDecisionDefinition({
				name: 'Invoice Approval',
				decisionDefinitionId: 'invoice-approval',
				version: 1,
				tenantId: '<default>',
			}),
			createDecisionDefinition({
				name: 'Invoice Approval',
				decisionDefinitionId: 'invoice-approval',
				version: 2,
				tenantId: '<tenant-A>',
			}),
		],
	}),
);

const EMPTY_DECISION_INSTANCES = HttpResponse.json(createQueryDecisionInstancesResponse());

const TENANT_A_SCOPED_REQUEST_SCHEMA = z.strictObject({
	page: z.strictObject({limit: z.literal(1000)}),
	filter: z.strictObject({isLatestVersion: z.literal(true), tenantId: z.literal('<tenant-A>')}),
});
const UNSCOPED_REQUEST_SCHEMA = z.strictObject({
	page: z.strictObject({limit: z.literal(1000)}),
	filter: z.strictObject({isLatestVersion: z.literal(true)}),
});
const FAILURE_RESPONSE = new HttpResponse(null, {status: 400});

function DecisionsHarness() {
	const search = validateDecisionsSearch(useSearch({strict: false}));

	return (
		<div style={{height: '100vh'}}>
			<Decisions search={search} />
		</div>
	);
}

function renderDecisionsPage(searchParams?: Record<string, string>) {
	const query = `?${new URLSearchParams({evaluated: 'true', failed: 'true', ...searchParams}).toString()}`;
	return renderWithRouter(DecisionsHarness, {
		path: '/operate/decisions',
		initialEntry: `/operate/decisions${query}`,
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
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);

		const screen = await renderDecisionsPage();

		await expect.element(screen.getByText('Instances states')).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).not.toBeInTheDocument();
	});

	it('should load the tenant value from the URL', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderDecisionsPage({tenantId: '<tenant-A>'});

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toMatchTextContent('Tenant A');
	});

	it('should disable the decision name until a tenant is selected', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderDecisionsPage();

		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toBeDisabled();
	});

	it('should set the tenant to the URL on change', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderDecisionsPage();
		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;

		await userEvent.click(screen.getByRole('combobox', {name: 'Select a tenant'}));
		await userEvent.click(screen.getByRole('option', {name: 'All tenants'}));

		await expect.poll(() => getSearch().tenantId).toBe('all');
	});

	it('should clear the decision and version filters when the tenant changes', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({
			decisionDefinitionId: 'invoice-approval',
			decisionDefinitionVersion: '1',
			tenantId: '<default>',
		});
		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;

		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toMatchTextContent('Invoice Approval');

		await userEvent.click(screen.getByRole('combobox', {name: 'Select a tenant'}));
		await userEvent.click(screen.getByRole('option', {name: 'Tenant A'}));

		await expect.poll(() => getSearch().tenantId).toBe('<tenant-A>');
		expect(getSearch().decisionDefinitionId).toBeUndefined();
		expect(getSearch().decisionDefinitionVersion).toBeUndefined();
	});

	it('should scope the decision-definitions request to the selected tenant', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({
				schema: TENANT_A_SCOPED_REQUEST_SCHEMA,
				successResponse: DECISION_DEFINITIONS,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderDecisionsPage({tenantId: '<tenant-A>'});

		await userEvent.click(screen.getByRole('combobox', {name: 'Name'}));
		await expect.element(screen.getByRole('option', {name: 'Invoice Approval'})).toBeVisible();
	});

	it('should not scope the decision-definitions request when "all tenants" is selected', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({
				schema: UNSCOPED_REQUEST_SCHEMA,
				successResponse: DECISION_DEFINITIONS,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
		);

		const screen = await renderDecisionsPage({tenantId: 'all'});

		await userEvent.click(screen.getByRole('combobox', {name: 'Name'}));
		await expect.element(screen.getByRole('option', {name: 'Invoice Approval - Default Tenant'})).toBeVisible();
	});

	it('should list one entry per tenant for a decision deployed in several tenants with all tenants selected', async ({
		worker,
	}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: TWO_TENANT_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({tenantId: 'all'});
		await userEvent.click(screen.getByRole('combobox', {name: 'Name'}));

		await expect.element(screen.getByRole('option', {name: 'Invoice Approval - Default Tenant'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Invoice Approval - Tenant A'})).toBeVisible();
	});

	it('should show the delete action after picking a tenant entry', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: TWO_TENANT_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({tenantId: 'all'});
		await userEvent.click(screen.getByRole('combobox', {name: 'Name'}));
		await userEvent.click(screen.getByRole('option', {name: 'Invoice Approval - Tenant A'}));

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toMatchTextContent('Tenant A');
		await expect.element(screen.getByRole('button', {name: /Delete DRD/})).toBeVisible();
		await expect.element(screen.getByText(/exists in more than one tenant/)).not.toBeInTheDocument();
	});

	it('should show the tenant of the bookmarked version with all tenants and switch to another tenant', async ({
		worker,
	}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: TWO_TENANT_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockCurrentUserEndpoint({successResponse: CURRENT_USER}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({
			tenantId: 'all',
			decisionDefinitionId: 'invoice-approval',
			decisionDefinitionVersion: '2',
		});

		await expect
			.element(screen.getByRole('combobox', {name: 'Name'}))
			.toMatchTextContent('Invoice Approval - Tenant A');

		await userEvent.click(screen.getByRole('combobox', {name: 'Name'}));
		await userEvent.click(screen.getByRole('option', {name: 'Invoice Approval - Default Tenant'}));

		await expect.element(screen.getByRole('combobox', {name: 'Select a tenant'})).toMatchTextContent('Default Tenant');
		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toMatchTextContent('Invoice Approval');
	});
});
