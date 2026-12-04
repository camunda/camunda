/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {userEvent} from 'vitest/browser';
import {
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint,
	mockCurrentUserEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createIncidentProcessInstanceStatisticsByError,
	createIncidentProcessInstanceStatisticsByDefinition,
} from '#/shared-test-modules/api-mocks/incident-statistics';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {IncidentsByError} from './IncidentsByError';

const REQUEST_SCHEMA = z.object({
	page: z.object({
		limit: z.literal(50),
		from: z.number().optional(),
	}),
});
const LONG_ERROR_MESSAGE = `${'word '.repeat(25)}tail that exceeds the limit`;
const TRUNCATED_ERROR_MESSAGE = 'word+'.repeat(19) + 'word';
const FAILURE_RESPONSE = new HttpResponse(null, {status: 400});
const ERROR_RESPONSE = new HttpResponse(null, {status: 500});

const PAGE_1_RESPONSE = HttpResponse.json(
	createPaginatedResponse({
		items: [
			createIncidentProcessInstanceStatisticsByError({
				errorHashCode: 1,
				errorMessage: 'Alpha Connection Timeout',
				activeInstancesWithErrorCount: 5,
			}),
			createIncidentProcessInstanceStatisticsByError({
				errorHashCode: 2,
				errorMessage: 'Beta Null Pointer',
				activeInstancesWithErrorCount: 3,
			}),
		],
		page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
	}),
);

const EMPTY_RESPONSE = HttpResponse.json(createPaginatedResponse());

const PAGE_1_OF_2_RESPONSE = HttpResponse.json(
	createPaginatedResponse({
		items: [
			createIncidentProcessInstanceStatisticsByError({
				errorHashCode: 1,
				errorMessage: 'Alpha Connection Timeout',
				activeInstancesWithErrorCount: 5,
			}),
			createIncidentProcessInstanceStatisticsByError({
				errorHashCode: 2,
				errorMessage: 'Beta Null Pointer',
				activeInstancesWithErrorCount: 3,
			}),
		],
		page: {totalItems: 4, startCursor: null, endCursor: null, hasMoreTotalItems: true},
	}),
);

const PAGE_2_RESPONSE = HttpResponse.json(
	createPaginatedResponse({
		items: [
			createIncidentProcessInstanceStatisticsByError({
				errorHashCode: 3,
				errorMessage: 'Page Two Only Error',
				activeInstancesWithErrorCount: 1,
			}),
		],
		page: {totalItems: 3, startCursor: null, endCursor: null, hasMoreTotalItems: false},
	}),
);

describe('<IncidentsByError />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
		vi.useRealTimers();
	});

	it('should render the list of incidents by error', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_1_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});

		await expect.element(screen.getByText('Alpha Connection Timeout')).toBeVisible();
		await expect.element(screen.getByText('Beta Null Pointer')).toBeVisible();
	});

	it('should fetch the next page when the bottom of the list is visible', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				once: true,
				schema: z.object({page: z.object({from: z.literal(0), limit: z.literal(50)})}),
				successResponse: PAGE_1_OF_2_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				once: true,
				schema: z.object({page: z.object({from: z.literal(2), limit: z.literal(50)})}),
				successResponse: PAGE_2_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});

		await expect.element(screen.getByText('Page Two Only Error')).toBeVisible();
		await expect.element(screen.getByText('Alpha Connection Timeout')).toBeVisible();
	});

	it('should distinguish similar incident messages by hash in drill-down links', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createIncidentProcessInstanceStatisticsByError({errorMessage: 'Connection timeout', errorHashCode: -481}),
							createIncidentProcessInstanceStatisticsByError({errorMessage: 'Connection timeout', errorHashCode: 0}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});

		await expect
			.element(screen.getByTestId('incident-byError').getByRole('link').nth(0))
			.toHaveAttribute('href', expect.stringContaining('errorMessage=Connection+timeout&incidentErrorHashCode=-481'));
		await expect
			.element(screen.getByTestId('incident-byError').getByRole('link').nth(1))
			.toHaveAttribute('href', expect.stringContaining('errorMessage=Connection+timeout&incidentErrorHashCode=0'));
	});

	it('should truncate long error messages to 100 characters in drill-down links', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createIncidentProcessInstanceStatisticsByError({errorMessage: LONG_ERROR_MESSAGE, errorHashCode: 7}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});

		await expect
			.element(screen.getByTestId('incident-byError').getByRole('link'))
			.toHaveAttribute(
				'href',
				expect.stringContaining(`errorMessage=${TRUNCATED_ERROR_MESSAGE}&incidentErrorHashCode=7`),
			);
	});

	it('should truncate long error messages in expanded process links', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createIncidentProcessInstanceStatisticsByError({errorMessage: LONG_ERROR_MESSAGE, errorHashCode: 7}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createIncidentProcessInstanceStatisticsByDefinition({
								processDefinitionId: 'orders',
								processDefinitionName: 'Orders',
								processDefinitionVersion: 2,
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));

		await expect
			.element(screen.getByRole('link', {name: /Orders/}))
			.toHaveAttribute(
				'href',
				expect.stringContaining(`errorMessage=${TRUNCATED_ERROR_MESSAGE}&incidentErrorHashCode=7`),
			);
	});

	it('should preserve incident hash and tenant for expanded process links', async ({worker}) => {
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
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createIncidentProcessInstanceStatisticsByError({errorMessage: 'Connection timeout', errorHashCode: -481}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createIncidentProcessInstanceStatisticsByDefinition({
								processDefinitionId: 'orders',
								processDefinitionName: 'Orders',
								processDefinitionVersion: 2,
								tenantId: '<tenant-A>',
							}),
							createIncidentProcessInstanceStatisticsByDefinition({
								processDefinitionId: 'orders',
								processDefinitionName: 'Orders',
								processDefinitionVersion: 2,
								tenantId: '<tenant-B>',
							}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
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
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));

		await expect
			.element(screen.getByRole('link', {name: /Tenant A/}))
			.toHaveAttribute(
				'href',
				expect.stringContaining(
					'process=orders&version=2&errorMessage=Connection+timeout&incidentErrorHashCode=-481&tenantId=%3Ctenant-A%3E',
				),
			);
		await expect
			.element(screen.getByRole('link', {name: /Tenant B/}))
			.toHaveAttribute(
				'href',
				expect.stringContaining(
					'process=orders&version=2&errorMessage=Connection+timeout&incidentErrorHashCode=-481&tenantId=%3Ctenant-B%3E',
				),
			);
	});

	const ALPHA_ERROR_RESPONSE = HttpResponse.json(
		createPaginatedResponse({
			items: [createIncidentProcessInstanceStatisticsByError({errorHashCode: 1, errorMessage: 'Alpha'})],
			page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);
	const ORDERS_V2_RESPONSE = HttpResponse.json(
		createPaginatedResponse({
			items: [
				createIncidentProcessInstanceStatisticsByDefinition({
					processDefinitionId: 'orders',
					processDefinitionName: 'Orders',
					processDefinitionVersion: 2,
					processDefinitionKey: 'orders-v2',
				}),
			],
			page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);
	const ORDERS_V3_RESPONSE = HttpResponse.json(
		createPaginatedResponse({
			items: [
				createIncidentProcessInstanceStatisticsByDefinition({
					processDefinitionId: 'orders',
					processDefinitionName: 'Orders',
					processDefinitionVersion: 3,
					processDefinitionKey: 'orders-v3',
				}),
			],
			page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);

	it('should show refreshed incident details when the parent refreshes while expanded', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({successResponse: ALPHA_ERROR_RESPONSE}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V2_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('link', {name: /Orders.*version 2/})).toBeVisible();

		worker.use(mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);

		await expect.element(screen.getByRole('link', {name: /Orders.*version 3/})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /Orders.*version 2/})).not.toBeInTheDocument();
	});

	it('should show incident details once a parent refresh recovers from an initial detail failure', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({successResponse: ALPHA_ERROR_RESPONSE}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ERROR_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('alert')).toHaveTextContent('Failed to load incident details');

		worker.use(mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);

		await expect.element(screen.getByRole('link', {name: /Orders.*version 3/})).toBeVisible();
		await expect.element(screen.getByRole('alert')).not.toBeInTheDocument();
	});

	it('should show fresh incident details when reopening a row after the parent refreshed while collapsed', async ({
		worker,
	}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({successResponse: ALPHA_ERROR_RESPONSE}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V2_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('link', {name: /Orders.*version 2/})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Collapse row'}));

		worker.use(mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));

		await expect.element(screen.getByRole('link', {name: /Orders.*version 3/})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /Orders.*version 2/})).not.toBeInTheDocument();
	});

	it('should show an error and keep focus in the row when a refresh fails', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({successResponse: ALPHA_ERROR_RESPONSE}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V2_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('link', {name: /Orders.*version 2/})).toBeVisible();
		await userEvent.tab();
		await userEvent.tab();
		await expect.element(screen.getByRole('link', {name: /Orders.*version 2/})).toHaveFocus();

		worker.use(mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ERROR_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);
		await expect.element(screen.getByRole('alert')).toHaveTextContent('Failed to load incident details');
		await expect.element(screen.getByRole('button', {name: 'Collapse row'})).toHaveFocus();

		worker.use(mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({successResponse: ORDERS_V3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);
		await expect.element(screen.getByRole('link', {name: /Orders.*version 3/})).toBeVisible();
		await expect.element(screen.getByRole('alert')).not.toBeInTheDocument();
	});

	it('should show an error state when the request fails', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: ERROR_RESPONSE,
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});

		await expect.element(screen.getByRole('table', {name: 'Process incidents by error message'})).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('should show the healthy-processes empty state when there are no incidents', async ({worker}) => {
		worker.use(
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: EMPTY_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
		);

		const screen = await renderWithRouter(() => <IncidentsByError />, {path: '/operate'});

		await expect.element(screen.getByRole('heading', {name: 'Process incidents by error message'})).toBeVisible();
		await expect.element(screen.getByText('Your processes are healthy')).toBeVisible();
	});
});
