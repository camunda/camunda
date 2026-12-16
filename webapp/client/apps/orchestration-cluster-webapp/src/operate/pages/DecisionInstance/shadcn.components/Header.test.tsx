/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect} from 'vitest';
import {HttpResponse} from 'msw';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {mockCurrentUserEndpoint, mockGetDecisionInstanceEndpoint} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createDecisionInstance} from '#/shared-test-modules/api-mocks/decision-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {Header} from './Header';

const DECISION_INSTANCE_ID = '123567';

function renderHeader(isDrdOpen = false) {
	return renderWithRouter(
		() => <Header decisionEvaluationInstanceKey={DECISION_INSTANCE_ID} onOpenDrd={() => {}} isDrdOpen={isDrdOpen} />,
		{
			path: '/operate/decisions/$decisionInstanceId',
			initialEntry: `/operate/decisions/${DECISION_INSTANCE_ID}`,
		},
	);
}

const CURRENT_USER_WITH_TENANTS = HttpResponse.json(
	createCurrentUser({
		tenants: [
			{tenantId: '<default>', name: 'Default Tenant', description: null},
			{tenantId: 'tenant-a', name: 'Tenant A', description: null},
		],
	}),
);

const enableMultiTenancy = () =>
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

const VERSION_LINK_NAME = 'View decision "Invoice Classification version 1" instances';
const VERSION_LINK_SEARCH =
	'decisionDefinitionId=invoiceClassification&decisionDefinitionVersion=1&evaluated=true&failed=true';

describe('<Header /> (design system) - instance details', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	it('should show a loading skeleton while the decision instance is loading', async ({worker}) => {
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance()),
				delay: 'infinite',
			}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByRole('cell', {name: 'Decision instance key'})).toBeVisible();
		await expect.element(screen.getByText('Invoice Classification')).not.toBeInTheDocument();
	});

	it('should show the decision instance details', async ({worker}) => {
		const decisionInstance = createDecisionInstance({evaluationDate: '2022-01-20T13:26:52'});
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(decisionInstance)}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByText('Invoice Classification')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Open decision requirements diagram'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'Decision instance key'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'Version'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'Evaluation date'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'Process instance key'})).toBeVisible();
		await expect
			.element(screen.getByRole('cell', {name: decisionInstance.decisionEvaluationInstanceKey}))
			.toBeVisible();
		await expect.element(screen.getByRole('cell', {name: '2022-01-20 13:26:52'})).toBeVisible();
	});

	it('should link to the decision version and the process instance', async ({worker}) => {
		const decisionInstance = createDecisionInstance();
		const processInstanceKey = decisionInstance.processInstanceKey ?? '';
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(decisionInstance)}),
		);

		const screen = await renderHeader();

		await expect
			.element(screen.getByRole('link', {name: VERSION_LINK_NAME}))
			.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}`);
		await expect.element(screen.getByRole('link', {name: VERSION_LINK_NAME})).toHaveTextContent('1');
		await expect
			.element(screen.getByRole('link', {name: `View process instance ${processInstanceKey}`}))
			.toHaveAttribute('href', `/operate/processes/${processInstanceKey}`);
		await expect
			.element(screen.getByRole('link', {name: `View process instance ${processInstanceKey}`}))
			.toHaveTextContent(processInstanceKey);
	});

	it('should show the failed state with one incident', async ({worker}) => {
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({state: 'FAILED'})),
			}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByText('1 incident')).toBeVisible();
	});
});

describe('<Header /> (design system) - multi-tenancy links', () => {
	afterEach(() => {
		sessionStorage.clear();
	});

	it.for([
		{tenantId: '<default>', tenantName: 'Default Tenant', encodedTenantId: '%3Cdefault%3E'},
		{tenantId: 'tenant-a', tenantName: 'Tenant A', encodedTenantId: 'tenant-a'},
	] as const)(
		'should scope the version link to the tenant of the instance when multi-tenancy is enabled',
		async ({tenantId, tenantName, encodedTenantId}, {worker}) => {
			enableMultiTenancy();
			worker.use(
				mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
				mockGetDecisionInstanceEndpoint({
					successResponse: HttpResponse.json(createDecisionInstance({tenantId})),
				}),
			);

			const screen = await renderHeader();

			await expect
				.element(screen.getByRole('link', {name: `${VERSION_LINK_NAME} - ${tenantName}`}))
				.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}&tenantId=${encodedTenantId}`);
		},
	);

	it('should not show the tenant or scope the link by tenant when multi-tenancy is disabled', async ({worker}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(createDecisionInstance())}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByText('Version')).toBeVisible();
		await expect.element(screen.getByText('Tenant')).not.toBeInTheDocument();
		await expect.element(screen.getByText('Default Tenant')).not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('link', {name: VERSION_LINK_NAME}))
			.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}`);
	});
});

describe('<Header /> (design system) - process instance and DRD button', () => {
	afterEach(() => {
		sessionStorage.clear();
	});

	it.for(['-1', ''] as const)(
		'should show no process instance link when the process instance key is "%s"',
		async (processInstanceKey, {worker}) => {
			enableMultiTenancy();
			worker.use(
				mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
				mockGetDecisionInstanceEndpoint({
					successResponse: HttpResponse.json(createDecisionInstance({processInstanceKey})),
				}),
			);

			const screen = await renderHeader();

			await expect.element(screen.getByText('None')).toBeVisible();
			await expect.element(screen.getByRole('link', {name: /View process instance/})).not.toBeInTheDocument();
		},
	);

	it('should hide the open DRD button while the DRD panel is open', async ({worker}) => {
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(createDecisionInstance())}),
		);

		const screen = await renderHeader(true);

		await expect.element(screen.getByText('Invoice Classification')).toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: 'Open decision requirements diagram'}))
			.not.toBeInTheDocument();
	});
});

describe('<Header /> (design system) - Business ID and tenant', () => {
	afterEach(() => {
		sessionStorage.clear();
	});

	it('should render the Business ID when present', async ({worker}) => {
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({businessId: 'order-12345'})),
			}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByText('Business ID')).toBeVisible();
		await expect.element(screen.getByText('order-12345')).toBeVisible();
	});

	it('should not render a Business ID when it is null', async ({worker}) => {
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({businessId: null})),
			}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByText('Version')).toBeVisible();
		await expect.element(screen.getByText('Business ID')).not.toBeInTheDocument();
	});

	it('should render the tenant name when multi-tenancy is enabled', async ({worker}) => {
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({tenantId: 'tenant-a'})),
			}),
		);

		const screen = await renderHeader();

		await expect.element(screen.getByText('Tenant')).toBeVisible();
		await expect.element(screen.getByText('Tenant A')).toBeVisible();
	});
});
