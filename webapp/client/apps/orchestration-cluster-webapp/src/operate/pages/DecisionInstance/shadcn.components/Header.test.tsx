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
import {formatEvaluationDate} from '#/operate/shared/utils/formatEvaluationDate';
import {Header} from './Header';

const DECISION_INSTANCE_ID = '123567';

function renderHeader({isDrdOpen = false, basepath}: {isDrdOpen?: boolean; basepath?: string} = {}) {
	return renderWithRouter(
		() => <Header decisionEvaluationInstanceKey={DECISION_INSTANCE_ID} onOpenDrd={() => {}} isDrdOpen={isDrdOpen} />,
		{
			path: '/operate/decisions/$decisionInstanceId',
			initialEntry: `${basepath ?? ''}/operate/decisions/${DECISION_INSTANCE_ID}`,
			basepath,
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
		// given
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance()),
				delay: 'infinite',
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByTestId('instance-header-skeleton')).toBeVisible();
	});

	it('should show the decision instance details', async ({worker}) => {
		// given
		const decisionInstance = createDecisionInstance();
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(decisionInstance)}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByTestId('EVALUATED-icon')).toBeVisible();
		await expect.element(screen.getByText('Invoice Classification')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Open decision requirements diagram'})).toBeVisible();
		await expect.element(screen.getByText('Decision instance key')).toBeVisible();
		await expect.element(screen.getByText('Version')).toBeVisible();
		await expect.element(screen.getByText('Evaluation date')).toBeVisible();
		await expect.element(screen.getByText('Process instance key')).toBeVisible();
		await expect.element(screen.getByText(decisionInstance.decisionEvaluationInstanceKey)).toBeVisible();
		await expect.element(screen.getByText(formatEvaluationDate(decisionInstance.evaluationDate))).toBeVisible();
	});

	it('should link to the decision version and the process instance', async ({worker}) => {
		// given
		const decisionInstance = createDecisionInstance();
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(decisionInstance)}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect
			.element(screen.getByRole('link', {name: VERSION_LINK_NAME}))
			.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}`);
		await expect
			.element(screen.getByRole('link', {name: `View process instance ${decisionInstance.processInstanceKey}`}))
			.toHaveAttribute('href', `/operate/processes/${decisionInstance.processInstanceKey}`);
	});

	it('should show the failed state with one incident', async ({worker}) => {
		// given
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({state: 'FAILED'})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByTestId('FAILED-icon')).toBeVisible();
		await expect.element(screen.getByText('1 incident')).toBeVisible();
	});

	it('should keep the links under the configured basepath', async ({worker}) => {
		// given
		const decisionInstance = createDecisionInstance();
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(decisionInstance)}),
		);

		// when
		const screen = await renderHeader({basepath: '/camunda'});

		// then
		await expect
			.element(screen.getByRole('link', {name: VERSION_LINK_NAME}))
			.toHaveAttribute('href', `/camunda/operate/decisions?${VERSION_LINK_SEARCH}`);
		await expect
			.element(screen.getByRole('link', {name: `View process instance ${decisionInstance.processInstanceKey}`}))
			.toHaveAttribute('href', `/camunda/operate/processes/${decisionInstance.processInstanceKey}`);
	});
});

describe('<Header /> (design system) - multi-tenancy links', () => {
	afterEach(() => {
		sessionStorage.clear();
	});

	it('should scope the version link to the default tenant when multi-tenancy is enabled', async ({worker}) => {
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(createDecisionInstance())}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect
			.element(screen.getByRole('link', {name: `${VERSION_LINK_NAME} - Default Tenant`}))
			.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}&tenantId=%3Cdefault%3E`);
	});

	it('should scope the version link to the tenant of the instance', async ({worker}) => {
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({tenantId: 'tenant-a'})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect
			.element(screen.getByRole('link', {name: `${VERSION_LINK_NAME} - Tenant A`}))
			.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}&tenantId=tenant-a`);
	});

	it('should not show the tenant or scope the link by tenant when multi-tenancy is disabled', async ({worker}) => {
		// given
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(createDecisionInstance())}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByText('Version')).toBeVisible();
		await expect.element(screen.getByText('Tenant', {exact: true})).not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('link', {name: VERSION_LINK_NAME}))
			.toHaveAttribute('href', `/operate/decisions?${VERSION_LINK_SEARCH}`);
	});
});

describe('<Header /> (design system) - process instance and DRD button', () => {
	afterEach(() => {
		sessionStorage.clear();
	});

	it('should show no process instance link when the process instance key is -1', async ({worker}) => {
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({processInstanceKey: '-1'})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByText('None')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /View process instance/})).not.toBeInTheDocument();
	});

	it('should show no process instance link when the process instance key is empty', async ({worker}) => {
		// given
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({processInstanceKey: ''})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByText('None')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /View process instance/})).not.toBeInTheDocument();
	});

	it('should hide the open DRD button while the DRD panel is open', async ({worker}) => {
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({successResponse: HttpResponse.json(createDecisionInstance())}),
		);

		// when
		const screen = await renderHeader({isDrdOpen: true});

		// then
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
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({businessId: 'order-12345'})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByText('Business ID')).toBeVisible();
		await expect.element(screen.getByText('order-12345')).toBeVisible();
	});

	it('should not render a Business ID when it is null', async ({worker}) => {
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({businessId: null})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByText('Version')).toBeVisible();
		await expect.element(screen.getByText('Business ID')).not.toBeInTheDocument();
	});

	it('should render the tenant name when multi-tenancy is enabled', async ({worker}) => {
		// given
		enableMultiTenancy();
		worker.use(
			mockCurrentUserEndpoint({successResponse: CURRENT_USER_WITH_TENANTS}),
			mockGetDecisionInstanceEndpoint({
				successResponse: HttpResponse.json(createDecisionInstance({tenantId: 'tenant-a'})),
			}),
		);

		// when
		const screen = await renderHeader();

		// then
		await expect.element(screen.getByText('Tenant')).toBeVisible();
		await expect.element(screen.getByText('Tenant A')).toBeVisible();
	});
});
