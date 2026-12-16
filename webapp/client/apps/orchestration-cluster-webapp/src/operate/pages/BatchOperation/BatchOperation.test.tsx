/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {useState} from 'react';
import {render} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetBatchOperationEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockSuspendBatchOperationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createBatchOperation,
	createBatchOperationItem,
	createQueryBatchOperationItemsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {BatchOperation, BatchOperationSkeleton} from './BatchOperation';

const BATCH_OPERATION_KEY = 'migrate-operation-123';

const EMPTY_ITEMS_RESPONSE = HttpResponse.json(createQueryBatchOperationItemsResponse());

function renderPage() {
	return renderWithRouter(() => <BatchOperation batchOperationKey={BATCH_OPERATION_KEY} />, {
		path: '/operate/batch-operations/$batchOperationKey',
		initialEntry: `/operate/batch-operations/${BATCH_OPERATION_KEY}`,
	});
}

describe('<BatchOperation />', () => {
	afterEach(() => {
		notificationsStore.reset();
	});

	it('should render the page title and operation details tiles', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({
						batchOperationKey: BATCH_OPERATION_KEY,
						batchOperationType: 'MIGRATE_PROCESS_INSTANCE',
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByRole('heading', {name: 'Migrate Process Instance'})).toBeVisible();
		await expect.element(screen.getByText('Summary of items')).toBeVisible();
		await expect.element(screen.getByText('Start date')).toBeVisible();
		await expect.element(screen.getByText('End date')).toBeVisible();
		await expect.element(screen.getByText('Actor')).toBeVisible();
	});

	it('should render the batch state and actor', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state: 'COMPLETED', actorId: 'demo'}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Completed'})).toBeVisible();
		await expect.element(screen.getByText('demo')).toBeVisible();
	});

	it('should render suspend and cancel actions for an active batch operation', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state: 'ACTIVE'}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'More actions'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Resume'})).not.toBeInTheDocument();
	});

	it('should show an error notification when the batch operation fails to load', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText('Failed to load batch operation details')).toBeVisible();
	});

	it('should show the forbidden state when the user lacks permission', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403}), {status: 403}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText('403 - You do not have permission to view this information')).toBeVisible();
	});

	it('should redirect to the batch operations list and notify when the batch operation is not found', async ({
		worker,
	}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 404}), {status: 404}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const renderedErrors: string[] = [];
		// Capture transient alerts that disappear before the redirect completes.
		const observer = new MutationObserver((mutations) => {
			for (const mutation of mutations) {
				for (const node of mutation.addedNodes) {
					if (node.textContent?.includes('Failed to load batch operation details')) {
						renderedErrors.push(node.textContent);
					}
				}
			}
		});
		observer.observe(document.body, {childList: true, subtree: true});

		try {
			const screen = await renderPage();

			await expect.poll(() => screen.router.state.location.pathname).toBe('/operate/batch-operations');
			await expect
				.poll(() => notificationsStore.notifications.map((notification) => notification.title))
				.toContain(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`);
			expect(renderedErrors).toEqual([]);
		} finally {
			observer.disconnect();
		}
	});

	it('should render normally on a later visit that finds the batch operation readable again', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 404}), {status: 404}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const firstVisit = await renderPage();
		await expect.poll(() => firstVisit.router.state.location.pathname).toBe('/operate/batch-operations');
		await expect
			.poll(() => notificationsStore.notifications.map((notification) => notification.title))
			.toContain(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`);
		await firstVisit.unmount();
		notificationsStore.reset();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, batchOperationType: 'CANCEL_PROCESS_INSTANCE'}),
				),
			}),
		);

		const secondVisit = await renderPage();

		await expect.element(secondVisit.getByRole('heading', {name: 'Cancel Process Instance'})).toBeVisible();
		expect(secondVisit.router.state.location.pathname).toBe(`/operate/batch-operations/${BATCH_OPERATION_KEY}`);
		expect(notificationsStore.notifications).toEqual([]);
	});

	it('should redirect and notify when a follow-up read after a successful action finds it gone', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state: 'ACTIVE'}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
			mockSuspendBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
		);

		const screen = await renderPage();
		await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 404}), {status: 404}),
			}),
		);

		await expect.poll(() => screen.router.state.location.pathname, {timeout: 8000}).toBe('/operate/batch-operations');
		await expect
			.poll(() => notificationsStore.notifications, {timeout: 8000})
			.toEqual([
				expect.objectContaining({
					kind: 'error',
					title: `Couldn't find batch operation ${BATCH_OPERATION_KEY}`,
				}),
			]);
	}, 10000);
});

describe('<BatchOperation /> refresh while unsettled', () => {
	const WAITING_TEXT = 'Waiting for items to be processed';
	const NO_ITEMS_TEXT = 'No items found';
	const UNCONFIRMED_TEXT = 'Items are not available yet. Reload the page to check again.';
	const POLLING_INTERVAL_MS = 5000;
	const SETTLED_AT = '2024-01-01T10:05:00.000Z';

	const batchResponse = (overrides?: Parameters<typeof createBatchOperation>[0]) =>
		HttpResponse.json(
			createBatchOperation({
				batchOperationKey: BATCH_OPERATION_KEY,
				state: 'COMPLETED',
				endDate: null,
				operationsTotalCount: 0,
				operationsCompletedCount: 0,
				operationsFailedCount: 0,
				...overrides,
			}),
		);
	const itemsResponse = (...processInstanceKeys: string[]) =>
		HttpResponse.json(
			createQueryBatchOperationItemsResponse({
				items: processInstanceKeys.map((processInstanceKey) =>
					createBatchOperationItem({itemKey: `item-${processInstanceKey}`, processInstanceKey}),
				),
			}),
		);
	const itemLink = (processInstanceKey: string) => ({name: `View process instance ${processInstanceKey}`});

	beforeEach(() => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
	});

	afterEach(() => {
		vi.useRealTimers();
	});

	it('should show the settled summary and items without a reload once the batch operation settles', async ({
		worker,
	}) => {
		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse()}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse()}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText(WAITING_TEXT)).toBeVisible();
		await expect.element(screen.getByText(NO_ITEMS_TEXT)).not.toBeInTheDocument();
		await expect.element(screen.getByLabelText('no items')).not.toBeInTheDocument();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: batchResponse({
					endDate: SETTLED_AT,
					operationsTotalCount: 2,
					operationsCompletedCount: 2,
				}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse('2251799813685281', '2251799813685282')}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS);

		await expect.element(screen.getByLabelText('2 successful')).toBeVisible();
		await expect.element(screen.getByRole('link', itemLink('2251799813685281'))).toBeVisible();
		await expect.element(screen.getByRole('link', itemLink('2251799813685282'))).toBeVisible();
		await expect.element(screen.getByText(WAITING_TEXT)).not.toBeInTheDocument();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: batchResponse({
					endDate: SETTLED_AT,
					operationsTotalCount: 9,
					operationsCompletedCount: 9,
				}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse('2251799813685299')}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS * 5);

		await expect.element(screen.getByLabelText('2 successful')).toBeVisible();
		await expect.element(screen.getByRole('link', itemLink('2251799813685299'))).not.toBeInTheDocument();
	});

	it('should refresh the items of the next batch operation after the previous one already refreshed', async ({
		worker,
	}) => {
		const unsettled = {state: 'ACTIVE', operationsTotalCount: 1, operationsCompletedCount: 0} as const;
		const settled = {endDate: SETTLED_AT, operationsTotalCount: 1, operationsCompletedCount: 1} as const;
		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({...unsettled, batchOperationKey: 'batch-a'})}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse()}),
		);

		function Harness() {
			const [key, setKey] = useState('batch-a');
			return (
				<>
					<button type="button" onClick={() => setKey('batch-b')}>
						Change operation
					</button>
					<BatchOperation batchOperationKey={key} />
				</>
			);
		}

		const screen = await renderWithRouter(Harness, {
			path: '/operate/batch-operations/$batchOperationKey',
			initialEntry: '/operate/batch-operations/batch-a',
		});
		await expect.element(screen.getByText(WAITING_TEXT)).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({...settled, batchOperationKey: 'batch-a'})}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse('2251799813685281')}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS);
		await expect.element(screen.getByRole('link', itemLink('2251799813685281'))).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({...unsettled, batchOperationKey: 'batch-b'})}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse()}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Change operation'}));
		await expect.element(screen.getByText(WAITING_TEXT)).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({...settled, batchOperationKey: 'batch-b'})}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse('2251799813685282')}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS);

		await expect.element(screen.getByRole('link', itemLink('2251799813685282'))).toBeVisible();
	});

	it('should fall back to an unconfirmed state once the refresh budget is used up', async ({worker}) => {
		const sentinel = batchResponse({state: 'ACTIVE', operationsTotalCount: 100, operationsCompletedCount: 1});
		worker.use(
			...Array.from({length: 24}, (_, index) =>
				mockGetBatchOperationEndpoint({
					successResponse: batchResponse({
						state: 'ACTIVE',
						operationsTotalCount: index + 2,
						operationsCompletedCount: 1,
					}),
					once: true,
				}),
			),
			mockGetBatchOperationEndpoint({successResponse: sentinel}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse()}),
		);

		const screen = await renderPage();
		await expect.element(screen.getByText(WAITING_TEXT)).toBeVisible();

		for (let poll = 1; poll < 24; poll++) {
			await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS);
			await expect.element(screen.getByLabelText(`${poll + 1} pending`)).toBeVisible();
		}
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS * 5);

		await expect.element(screen.getByText(UNCONFIRMED_TEXT)).toBeVisible();
		await expect.element(screen.getByLabelText('99 pending')).not.toBeInTheDocument();
	});

	it('should stay on the last known state after a failed refresh', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse()}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse()}),
		);

		const screen = await renderPage();
		await expect.element(screen.getByText(WAITING_TEXT)).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
				once: true,
			}),
			mockGetBatchOperationEndpoint({
				successResponse: batchResponse({endDate: SETTLED_AT, operationsTotalCount: 7, operationsCompletedCount: 7}),
			}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS * 5);

		await expect.element(screen.getByText(UNCONFIRMED_TEXT)).toBeVisible();
		await expect.element(screen.getByLabelText('7 successful')).not.toBeInTheDocument();
	});

	it('should recover from a failed initial items request once the batch operation settles', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({state: 'ACTIVE', operationsTotalCount: 1})}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);

		const screen = await renderPage();
		await expect.element(screen.getByText('The items may be out of date. Retry loading them.')).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: batchResponse({endDate: SETTLED_AT, operationsTotalCount: 1, operationsCompletedCount: 1}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse('2251799813685281')}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS);

		await expect.element(screen.getByRole('link', itemLink('2251799813685281'))).toBeVisible();
	});

	it('should keep the error of a forbidden items request instead of refreshing it', async ({worker}) => {
		const forbidden = HttpResponse.json(createProblemDetails({status: 403}), {status: 403});
		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({state: 'ACTIVE', operationsTotalCount: 1})}),
			mockQueryBatchOperationItemsEndpoint({successResponse: forbidden}),
		);

		const screen = await renderPage();
		await expect.element(screen.getByRole('alert')).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: batchResponse({endDate: SETTLED_AT, operationsTotalCount: 1, operationsCompletedCount: 1}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse('2251799813685281')}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS * 3);

		await expect.element(screen.getByLabelText('1 successful')).toBeVisible();
		await expect.element(screen.getByRole('link', itemLink('2251799813685281'))).not.toBeInTheDocument();
		await expect.element(screen.getByRole('alert')).toBeVisible();
	});

	it.for([
		{name: 'suspended', state: 'SUSPENDED', endDate: null},
		{name: 'canceled', state: 'CANCELED', endDate: SETTLED_AT},
		{name: 'settled completed', state: 'COMPLETED', endDate: SETTLED_AT},
		{name: 'settled failed', state: 'FAILED', endDate: SETTLED_AT},
	] as const)('should keep the real zero of a $name batch operation', async ({state, endDate}, {worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({successResponse: batchResponse({state, endDate})}),
			mockQueryBatchOperationItemsEndpoint({successResponse: itemsResponse()}),
		);

		const screen = await renderPage();
		await expect.element(screen.getByText(NO_ITEMS_TEXT)).toBeVisible();
		await expect.element(screen.getByLabelText('no items')).toBeVisible();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: batchResponse({state, endDate, operationsTotalCount: 4, operationsCompletedCount: 4}),
			}),
		);
		await vi.advanceTimersByTimeAsync(POLLING_INTERVAL_MS * 5);

		await expect.element(screen.getByLabelText('4 successful')).not.toBeInTheDocument();
		await expect.element(screen.getByText(WAITING_TEXT)).not.toBeInTheDocument();
	});
});

describe('<BatchOperationSkeleton />', () => {
	it('should render placeholder tiles for every tile the loaded page shows', async () => {
		const screen = await render(<BatchOperationSkeleton />);

		await expect.element(screen.getByText('Batch state')).toBeVisible();
		await expect.element(screen.getByText('Summary of items')).toBeVisible();
		await expect.element(screen.getByText('Start date')).toBeVisible();
		await expect.element(screen.getByText('End date')).toBeVisible();
		await expect.element(screen.getByText('Actor')).toBeVisible();
	});
});
