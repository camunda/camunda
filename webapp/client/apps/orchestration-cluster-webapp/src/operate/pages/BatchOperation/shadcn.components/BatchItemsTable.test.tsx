/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {userEvent} from 'vitest/browser';
import {useParams} from '@tanstack/react-router';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {mockQueryBatchOperationItemsEndpoint} from '#/shared-test-modules/mock-handlers';
import {
	createBatchOperationItem,
	createQueryBatchOperationItemsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {BatchItemsTable} from './BatchItemsTable';

const BATCH_OPERATION_KEY = 'migrate-operation-123';
const ITEMS_LOAD_ERROR = HttpResponse.json(createProblemDetails({status: 500}), {status: 500});
const SINGLE_PAGE = {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false};

function renderBatchItemsTable(batchOperationType: React.ComponentProps<typeof BatchItemsTable>['batchOperationType']) {
	return renderWithRouter(
		() => (
			<div style={{height: '100vh', display: 'flex', flexDirection: 'column'}}>
				<BatchItemsTable batchOperationKey={BATCH_OPERATION_KEY} batchOperationType={batchOperationType} />
			</div>
		),
		{
			path: '/operate/batch-operations/$batchOperationKey',
			initialEntry: `/operate/batch-operations/${BATCH_OPERATION_KEY}`,
		},
	);
}

function renderBatchItemsTableForRouteKey() {
	return renderWithRouter(
		() => {
			const {batchOperationKey} = useParams({strict: false});
			return (
				<div style={{height: '100vh', display: 'flex', flexDirection: 'column'}}>
					<BatchItemsTable batchOperationKey={batchOperationKey ?? ''} batchOperationType="CANCEL_PROCESS_INSTANCE" />
				</div>
			);
		},
		{
			path: '/operate/batch-operations/$batchOperationKey',
			initialEntry: `/operate/batch-operations/${BATCH_OPERATION_KEY}`,
		},
	);
}

function renderScrollableBatchItemsTable() {
	return renderWithRouter(
		() => (
			<div style={{height: '400px', display: 'flex', flexDirection: 'column'}}>
				<BatchItemsTable batchOperationKey={BATCH_OPERATION_KEY} batchOperationType="CANCEL_PROCESS_INSTANCE" />
			</div>
		),
		{
			path: '/operate/batch-operations/$batchOperationKey',
			initialEntry: `/operate/batch-operations/${BATCH_OPERATION_KEY}`,
		},
	);
}

function itemsPage(from: number) {
	return HttpResponse.json(
		createQueryBatchOperationItemsResponse({
			items: Array.from({length: 50}, (_, index) =>
				createBatchOperationItem({itemKey: `item-${from + index}`, processInstanceKey: `${from + index}`}),
			),
			page: {totalItems: 150, hasMoreTotalItems: false},
		}),
	);
}

function mockItemsFrom(from: number, successResponse: Response) {
	return mockQueryBatchOperationItemsEndpoint({
		schema: z.object({page: z.object({from: z.literal(from)})}),
		successResponse,
		failureResponse: new HttpResponse(null, {status: 400}),
	});
}

describe('<BatchItemsTable />', () => {
	it('should show a loading table instead of the empty state until the first response arrives', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				delay: 'infinite',
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(screen.getByText('No items yet')).not.toBeInTheDocument();
	});

	it('should render the empty state when there are no items', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByText('No items yet')).toBeVisible();
	});

	it('should expose an initial failure and allow retry', async ({worker}) => {
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR}));

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(screen.getByText('No items yet')).not.toBeInTheDocument();
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('No items yet')).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should warn on a failed refetch without hiding cached links or item failures, then recover', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								state: 'FAILED',
								errorMessage: 'Failed to migrate',
								processInstanceKey: '2251799813685250',
							}),
						],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('MIGRATE_PROCESS_INSTANCE');
		const link = screen.getByRole('link', {name: 'View process instance 2251799813685250'});
		await expect.element(link).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR}));
		window.dispatchEvent(new Event('visibilitychange'));

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(link).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details'}));
		await expect.element(screen.getByText('Failure reason: Failed to migrate')).toBeVisible();
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '2251799813685251'})],
					}),
				),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685251'})).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should render a process instance link for a non-completed process instance deletion item', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								state: 'FAILED',
								processInstanceKey: '2251799813685250',
								operationType: 'DELETE_PROCESS_INSTANCE',
							}),
						],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('DELETE_PROCESS_INSTANCE');

		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'})).toBeVisible();
	});

	it('should show a fallback instead of a link for an item without a process instance', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '-1'})],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByText('No process instance')).toBeVisible();
		await expect.element(screen.getByRole('link')).not.toBeInTheDocument();
	});

	it('should not render a process instance link for a completed process instance deletion item', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								state: 'COMPLETED',
								processInstanceKey: '2251799813685250',
								operationType: 'DELETE_PROCESS_INSTANCE',
							}),
						],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('DELETE_PROCESS_INSTANCE');

		await expect.element(screen.getByText('2251799813685250')).toBeVisible();
		await expect.element(screen.getByRole('link')).not.toBeInTheDocument();
	});

	it('should render the decision instance key as plain text', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								itemKey: '2251799813702856-1',
								state: 'FAILED',
								operationType: 'DELETE_DECISION_INSTANCE',
							}),
						],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('DELETE_DECISION_INSTANCE');

		await expect.element(screen.getByText('Decision instance key', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('2251799813702856-1')).toBeVisible();
		await expect.element(screen.getByRole('link')).not.toBeInTheDocument();
	});

	it('should render an incident key column for a resolve incident operation', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								itemKey: 'incident-key-1',
								processInstanceKey: '2251799813685250',
								state: 'COMPLETED',
								operationType: 'RESOLVE_INCIDENT',
							}),
						],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('RESOLVE_INCIDENT');

		await expect.element(screen.getByText('Incident key', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('incident-key-1')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'})).toBeVisible();
	});

	it('should show the failure reason of a failed item in an expandable row', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({itemKey: 'failed-item', state: 'FAILED', errorMessage: 'Something went wrong'}),
							createBatchOperationItem({itemKey: 'completed-item', state: 'COMPLETED'}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByText(/^Failed$/)).toBeVisible();
		await expect.element(screen.getByText('Failure reason: Something went wrong')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Show failure details'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Show failure details'}));

		await expect.element(screen.getByText('Failure reason: Something went wrong')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Hide failure details'})).toBeVisible();
	});

	it('should load the previous page when retrying after it fails', async ({worker}) => {
		worker.use(mockItemsFrom(0, itemsPage(0)));

		const screen = await renderWithRouter(
			() => (
				<div style={{height: '400px', display: 'flex', flexDirection: 'column'}}>
					<BatchItemsTable batchOperationKey={BATCH_OPERATION_KEY} batchOperationType="CANCEL_PROCESS_INSTANCE" />
				</div>
			),
			{
				path: '/operate/batch-operations/$batchOperationKey',
				initialEntry: `/operate/batch-operations/${BATCH_OPERATION_KEY}`,
			},
		);
		const table = screen.getByRole('table');
		await expect.element(screen.getByRole('link', {name: 'View process instance 0'})).toBeVisible();
		worker.use(mockItemsFrom(50, itemsPage(50)));
		await userEvent.wheel(table, {delta: {y: 100_000}});
		await expect.element(screen.getByRole('link', {name: 'View process instance 50'})).toBeVisible();
		worker.use(mockItemsFrom(100, itemsPage(100)));
		await userEvent.wheel(table, {delta: {y: 100_000}});
		await expect.element(screen.getByRole('link', {name: 'View process instance 100'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View process instance 0'})).not.toBeInTheDocument();
		worker.use(mockItemsFrom(0, ITEMS_LOAD_ERROR));
		await userEvent.wheel(table, {delta: {y: -100_000}});
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();

		worker.use(mockItemsFrom(0, itemsPage(0)));
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(screen.getByRole('link', {name: 'View process instance 0'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View process instance 50'})).toBeInTheDocument();
		await expect.element(screen.getByRole('link', {name: 'View process instance 100'})).not.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should show the fetch error instead of the empty state when a refetch of an empty result fails', async ({
		worker,
	}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);
		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');
		await expect.element(screen.getByText('No items yet')).toBeVisible();

		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR}));
		window.dispatchEvent(new Event('visibilitychange'));

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(screen.getByText('No items yet')).not.toBeInTheDocument();
	});

	it('should request the failed next page again and keep the first page when retrying', async ({worker}) => {
		worker.use(mockItemsFrom(0, itemsPage(0)));
		const screen = await renderScrollableBatchItemsTable();
		await expect.element(screen.getByRole('link', {name: 'View process instance 0'})).toBeVisible();
		worker.use(mockItemsFrom(50, ITEMS_LOAD_ERROR));
		await userEvent.wheel(screen.getByRole('table'), {delta: {y: 100_000}});
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();

		worker.use(mockItemsFrom(50, itemsPage(50)));
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(screen.getByRole('link', {name: 'View process instance 50'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View process instance 0'})).toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should show loading instead of the cached rows when the batch operation key changes', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({filter: z.object({batchOperationKey: z.literal(BATCH_OPERATION_KEY)})}),
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '2251799813685250'})],
						page: SINGLE_PAGE,
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		const screen = await renderBatchItemsTableForRouteKey();
		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'})).toBeVisible();

		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({filter: z.object({batchOperationKey: z.literal('other-operation-456')})}),
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				failureResponse: new HttpResponse(null, {status: 400}),
				delay: 'infinite',
			}),
		);
		await screen.router.navigate({
			to: '/operate/batch-operations/$batchOperationKey',
			params: {batchOperationKey: 'other-operation-456'},
		});

		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'}))
			.not.toBeInTheDocument();
		await expect.element(screen.getByText('No items yet')).not.toBeInTheDocument();
	});

	it('should keep the process instance link of a completed item of a non-deletion operation', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({state: 'COMPLETED', processInstanceKey: '2251799813685250'})],
						page: SINGLE_PAGE,
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'})).toBeVisible();
	});
});
