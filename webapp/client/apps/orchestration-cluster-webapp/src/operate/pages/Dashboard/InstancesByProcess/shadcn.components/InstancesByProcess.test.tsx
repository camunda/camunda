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
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockGetProcessDefinitionInstanceVersionStatisticsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinitionInstanceStatistics,
	createProcessDefinitionInstanceVersionStatistics,
} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {InstancesByProcess} from './InstancesByProcess';

const REQUEST_SCHEMA = z.object({
	sort: z.array(
		z.object({
			field: z.enum(['activeInstancesWithIncidentCount', 'activeInstancesWithoutIncidentCount']),
			order: z.literal('DESC'),
		}),
	),
	page: z.object({
		limit: z.literal(50),
		from: z.number().optional(),
	}),
});
const FAILURE_RESPONSE = new HttpResponse(null, {status: 400});
const ERROR_RESPONSE = new HttpResponse(null, {status: 500});
const NO_DRAINING_RESPONSE = HttpResponse.json(createQueryProcessDefinitionsResponse());
const ALPHA_PROCESS_LINK_NAME = '1 instance with incidents Alpha Process – 6 instances in 1 version 5 active instances';
const BETA_PROCESS_LINK_NAME = '0 instances with incidents Beta Process – 3 instances in 1 version 3 active instances';

const PAGE_1_RESPONSE = HttpResponse.json(
	createPaginatedResponse({
		items: [
			createProcessDefinitionInstanceStatistics({
				processDefinitionId: 'p1',
				latestProcessDefinitionName: 'Alpha Process',
				activeInstancesWithoutIncidentCount: 5,
				activeInstancesWithIncidentCount: 1,
			}),
			createProcessDefinitionInstanceStatistics({
				processDefinitionId: 'p2',
				latestProcessDefinitionName: 'Beta Process',
				activeInstancesWithoutIncidentCount: 3,
			}),
		],
		page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
	}),
);

describe('<InstancesByProcess />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
		vi.useRealTimers();
	});

	it('should render the list of instances by process', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_1_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});

		await expect.element(screen.getByRole('link', {name: ALPHA_PROCESS_LINK_NAME})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: BETA_PROCESS_LINK_NAME})).toBeVisible();
	});

	it('should show an error state when the request fails', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: ERROR_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});

		await expect.element(screen.getByRole('table', {name: 'Process instances by name'})).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('should show a draining indicator for process definitions scheduled for deletion', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_1_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({processDefinitionId: 'p2', state: 'DRAINING'})],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});

		const betaProcessLink = screen.getByRole('link', {name: BETA_PROCESS_LINK_NAME});
		const alphaProcessLink = screen.getByRole('link', {name: ALPHA_PROCESS_LINK_NAME});
		await expect.element(betaProcessLink).toBeVisible();
		await expect.element(alphaProcessLink).toBeVisible();

		await expect.element(betaProcessLink.getByTestId('draining-indicator')).toBeVisible();
		await expect.element(betaProcessLink.getByTestId('draining-indicator')).not.toHaveAttribute('tabindex');
		await expect.element(alphaProcessLink.getByTestId('draining-indicator')).not.toBeInTheDocument();
	});

	it('should show a draining indicator for a specific draining version when expanded', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'p1',
								latestProcessDefinitionName: 'Alpha Process',
								hasMultipleVersions: true,
								activeInstancesWithoutIncidentCount: 4,
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({processDefinitionId: 'p1', processDefinitionKey: 'v2', state: 'DRAINING'}),
						],
					}),
				),
			}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceVersionStatistics({
								processDefinitionId: 'p1',
								processDefinitionKey: 'v2',
								processDefinitionVersion: 2,
								activeInstancesWithoutIncidentCount: 3,
							}),
							createProcessDefinitionInstanceVersionStatistics({
								processDefinitionId: 'p1',
								processDefinitionKey: 'v1',
								processDefinitionVersion: 1,
								activeInstancesWithoutIncidentCount: 1,
							}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});

		await expect.element(screen.getByText(/Alpha Process/)).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));

		const version2Link = screen.getByRole('link').filter({hasText: /version 2/});
		const version1Link = screen.getByRole('link').filter({hasText: /version 1/});
		await expect.element(version2Link).toBeVisible();
		await expect.element(version1Link).toBeVisible();

		await expect.element(version2Link.getByTestId('draining-indicator')).toBeVisible();
		await expect.element(version1Link.getByTestId('draining-indicator')).not.toBeInTheDocument();
	});

	const ALPHA_PARENT_RESPONSE = HttpResponse.json(
		createPaginatedResponse({
			items: [
				createProcessDefinitionInstanceStatistics({
					processDefinitionId: 'p1',
					latestProcessDefinitionName: 'Alpha Process',
					hasMultipleVersions: true,
					activeInstancesWithoutIncidentCount: 4,
				}),
			],
			page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);
	const VERSION_2_RESPONSE = HttpResponse.json(
		createPaginatedResponse({
			items: [
				createProcessDefinitionInstanceVersionStatistics({
					processDefinitionId: 'p1',
					processDefinitionKey: 'v2',
					processDefinitionVersion: 2,
					activeInstancesWithoutIncidentCount: 3,
				}),
			],
			page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);
	const VERSION_3_RESPONSE = HttpResponse.json(
		createPaginatedResponse({
			items: [
				createProcessDefinitionInstanceVersionStatistics({
					processDefinitionId: 'p1',
					processDefinitionKey: 'v3',
					processDefinitionVersion: 3,
					activeInstancesWithoutIncidentCount: 3,
				}),
			],
			page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);

	it('should show refreshed version details when the parent refreshes while expanded', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({successResponse: ALPHA_PARENT_RESPONSE}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_2_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('link').filter({hasText: /version 2/})).toBeVisible();

		worker.use(mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);

		await expect.element(screen.getByRole('link').filter({hasText: /version 3/})).toBeVisible();
		await expect.element(screen.getByRole('link').filter({hasText: /version 2/})).not.toBeInTheDocument();
	});

	it('should show version details once a parent refresh recovers from an initial detail failure', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({successResponse: ALPHA_PARENT_RESPONSE}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: ERROR_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('alert')).toHaveTextContent('Failed to load version details');

		worker.use(mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);

		await expect.element(screen.getByRole('link').filter({hasText: /version 3/})).toBeVisible();
		await expect.element(screen.getByRole('alert')).not.toBeInTheDocument();
	});

	it('should show fresh version details when reopening a row after the parent refreshed while collapsed', async ({
		worker,
	}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({successResponse: ALPHA_PARENT_RESPONSE}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_2_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('link').filter({hasText: /version 2/})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Collapse row'}));

		worker.use(mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));

		await expect.element(screen.getByRole('link').filter({hasText: /version 3/})).toBeVisible();
		await expect.element(screen.getByRole('link').filter({hasText: /version 2/})).not.toBeInTheDocument();
	});

	it('should show an error and keep focus in the row when a refresh fails', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({successResponse: ALPHA_PARENT_RESPONSE}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_2_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});
		await expect.element(screen.getByRole('button', {name: 'Expand row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}));
		await expect.element(screen.getByRole('link').filter({hasText: /version 2/})).toBeVisible();
		await userEvent.tab();
		await userEvent.tab();
		await expect.element(screen.getByRole('link').filter({hasText: /version 2/})).toHaveFocus();

		worker.use(mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: ERROR_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);
		await expect.element(screen.getByRole('alert')).toHaveTextContent('Failed to load version details');
		await expect.element(screen.getByRole('button', {name: 'Collapse row'})).toHaveFocus();

		worker.use(mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({successResponse: VERSION_3_RESPONSE}));
		await vi.advanceTimersByTimeAsync(5000);
		await expect.element(screen.getByRole('link').filter({hasText: /version 3/})).toBeVisible();
		await expect.element(screen.getByRole('alert')).not.toBeInTheDocument();
	});
});

describe('<InstancesByProcess /> pagination', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	const buildPage = (processDefinitionId: string, name: string) =>
		HttpResponse.json(
			createPaginatedResponse({
				items: [
					createProcessDefinitionInstanceStatistics({
						processDefinitionId,
						latestProcessDefinitionName: name,
						activeInstancesWithoutIncidentCount: 2,
					}),
				],
				page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
			}),
		);

	it('should load the next page when the bottom of the list is visible', async ({worker}) => {
		// given
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				once: true,
				successResponse: buildPage('p1', 'Alpha Process'),
			}),
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: z.object({page: z.object({from: z.literal(1), limit: z.literal(50)})}),
				successResponse: buildPage('p2', 'Beta Process'),
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);
		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-preview'});

		await expect.element(screen.getByRole('link', {name: /Beta Process/})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /Alpha Process/})).toBeVisible();
	});
});
