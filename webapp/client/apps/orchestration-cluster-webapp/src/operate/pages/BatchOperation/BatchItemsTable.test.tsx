/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {describe, expect} from 'vitest';
import {HttpResponse} from 'msw';
import {userEvent} from 'vitest/browser';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {mockQueryBatchOperationItemsEndpoint} from '#/shared-test-modules/mock-handlers';
import {
	createBatchOperationItem,
	createQueryBatchOperationItemsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {BatchItemsTable} from './BatchItemsTable';
import {useBatchOperationItems} from './useBatchOperationItems';

const BATCH_OPERATION_KEY = 'migrate-operation-123';
const BATCH_OPERATION_LIST_PATH = '/operate/batch-operations';
const ITEMS_LOAD_ERROR = HttpResponse.json(createProblemDetails({status: 500}), {status: 500});

function renderBatchItemsTable(
	batchOperationType: React.ComponentProps<typeof BatchItemsTable>['batchOperationType'],
	basepath = '',
) {
	return renderWithRouter(
		() => (
			<div style={{height: '100vh', display: 'flex', flexDirection: 'column'}}>
				<BatchItemsTable batchOperationKey={BATCH_OPERATION_KEY} batchOperationType={batchOperationType} />
			</div>
		),
		{
			path: BATCH_OPERATION_LIST_PATH,
			basepath,
			initialEntry: `${basepath}${BATCH_OPERATION_LIST_PATH}`,
		},
	);
}

function renderPaginationHarness() {
	function Harness() {
		const [itemsRefreshToken, setItemsRefreshToken] = useState(0);
		const {fetchNextPage, fetchPreviousPage, isFetching} = useBatchOperationItems(
			BATCH_OPERATION_KEY,
			itemsRefreshToken,
		);
		return (
			<div style={{height: '100vh', display: 'flex', flexDirection: 'column'}}>
				<button type="button" onClick={() => void fetchNextPage()}>
					Load next page
				</button>
				<button type="button" onClick={() => void fetchPreviousPage()}>
					Load previous page
				</button>
				<button type="button" onClick={() => setItemsRefreshToken(1)}>
					Settle
				</button>
				{isFetching ? <p>Refreshing</p> : null}
				<BatchItemsTable batchOperationKey={BATCH_OPERATION_KEY} batchOperationType="MIGRATE_PROCESS_INSTANCE" />
			</div>
		);
	}

	return renderWithRouter(Harness, {path: BATCH_OPERATION_LIST_PATH});
}

function paginatedItemsResponse(offset: number) {
	return HttpResponse.json(
		createQueryBatchOperationItemsResponse({
			items: [
				createBatchOperationItem({
					itemKey: `item-${offset}`,
					processInstanceKey: `2251799813685${offset}`,
				}),
			],
			page: {totalItems: 150, hasMoreTotalItems: true},
		}),
	);
}

describe('<BatchItemsTable />', () => {
	it.for([
		{state: 'ACTIVE', processInstanceKey: '2251799813685601'},
		{state: 'FAILED', processInstanceKey: '2251799813685602'},
	] as const)(
		'should not highlight the item when the item state is $state and no error message is present',
		async ({state, processInstanceKey}, {worker}) => {
			worker.use(
				mockQueryBatchOperationItemsEndpoint({
					successResponse: HttpResponse.json(
						createQueryBatchOperationItemsResponse({
							items: [createBatchOperationItem({state, processInstanceKey, errorMessage: null})],
						}),
					),
				}),
			);
			const screen = await renderBatchItemsTable('MIGRATE_PROCESS_INSTANCE');
			const row = screen.getByRole('row', {
				name: new RegExp(`View process instance ${processInstanceKey}`),
			});

			await expect.element(row).toBeVisible();
			await expect.poll(() => getComputedStyle(row.element()).boxShadow).toBe('none');
		},
	);

	it('should highlight the item when the item state is COMPLETED and no error message is present', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								state: 'COMPLETED',
								processInstanceKey: '2251799813685603',
								errorMessage: null,
							}),
						],
					}),
				),
			}),
		);
		const screen = await renderBatchItemsTable('MIGRATE_PROCESS_INSTANCE');
		const row = screen.getByRole('row', {name: /View process instance 2251799813685603/});

		await expect.element(row).toBeVisible();
		await expect.poll(() => getComputedStyle(row.element()).boxShadow).not.toBe('none');
	});

	it('should show a skeleton instead of the empty state until the first response arrives', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				delay: 'infinite',
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByTestId('batch-items-table')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(screen.getByText('No items found')).not.toBeInTheDocument();
	});

	it('should render the empty state when there are no items', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByText('No items found')).toBeVisible();
	});

	it('should expose an initial failure and allow retry without leaving the detail page', async ({worker}) => {
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR}));

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(screen.getByText('No items found')).not.toBeInTheDocument();
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
		await expect.element(screen.getByText('No items found')).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should expose a failed refetch of an empty result instead of reporting a successful empty state', async ({
		worker,
	}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');
		await expect.element(screen.getByText('No items found')).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR}));
		await screen.queryClient.invalidateQueries({queryKey: ['batchOperationItems', BATCH_OPERATION_KEY]});

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(screen.getByText('No items found')).not.toBeInTheDocument();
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
						page: {totalItems: 60, hasMoreTotalItems: true},
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('MIGRATE_PROCESS_INSTANCE');
		const link = screen.getByRole('link', {name: 'View process instance 2251799813685250'});
		await expect.element(link).toBeVisible();
		await expect.element(screen.getByRole('heading', {name: /60\+ results/})).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR}));
		await screen.queryClient.invalidateQueries({queryKey: ['batchOperationItems', BATCH_OPERATION_KEY]});

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(link).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: /Show failure details for item/}));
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

	it('should retry the failed next-page offset instead of reloading only cached pages', async ({worker}) => {
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(0), once: true}));

		const screen = await renderPaginationHarness();
		const firstLink = screen.getByRole('link', {name: 'View process instance 22517998136850'});
		await expect.element(firstLink).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR, once: true}));
		await userEvent.click(screen.getByRole('button', {name: 'Load next page'}));

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(firstLink).toBeVisible();
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({from: z.literal(50), limit: z.literal(50)})}),
				successResponse: paginatedItemsResponse(50),
				failureResponse: ITEMS_LOAD_ERROR,
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(screen.getByRole('link', {name: 'View process instance 225179981368550'})).toBeVisible();
		await expect.element(firstLink).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should apply the owed refresh and the requested next page when paging starts during the refresh', async ({
		worker,
	}) => {
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(0), once: true}));
		const screen = await renderPaginationHarness();
		await expect.element(screen.getByRole('link', {name: 'View process instance 22517998136850'})).toBeVisible();

		const refreshedBody = await paginatedItemsResponse(7).text();
		const {readable, writable} = new TransformStream<Uint8Array>();
		const heldRefresh = new HttpResponse(readable, {headers: {'Content-Type': 'application/json'}});
		worker.use(
			mockQueryBatchOperationItemsEndpoint({successResponse: heldRefresh, once: true}),
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({from: z.literal(50), limit: z.literal(50)})}),
				successResponse: paginatedItemsResponse(50),
				failureResponse: ITEMS_LOAD_ERROR,
				once: true,
			}),
		);

		await userEvent.click(screen.getByRole('button', {name: 'Settle'}));
		await expect.element(screen.getByText('Refreshing')).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Load next page'}));
		const writer = writable.getWriter();
		await writer.write(new TextEncoder().encode(refreshedBody));
		await writer.close();

		await expect.element(screen.getByRole('link', {name: 'View process instance 22517998136857'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View process instance 225179981368550'})).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: 'View process instance 22517998136850'}))
			.not.toBeInTheDocument();
	});

	it('should retry the failed previous-page offset and retain only the two-page window', async ({worker}) => {
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(0), once: true}));

		const screen = await renderPaginationHarness();
		const firstLink = screen.getByRole('link', {name: 'View process instance 22517998136850'});
		await expect.element(firstLink).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(50), once: true}));
		await userEvent.click(screen.getByRole('button', {name: 'Load next page'}));
		const secondLink = screen.getByRole('link', {name: 'View process instance 225179981368550'});
		await expect.element(secondLink).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(100), once: true}));
		await userEvent.click(screen.getByRole('button', {name: 'Load next page'}));
		const thirdLink = screen.getByRole('link', {name: 'View process instance 2251799813685100'});
		await expect.element(thirdLink).toBeVisible();
		await expect.element(firstLink).not.toBeInTheDocument();

		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR, once: true}));
		await userEvent.click(screen.getByRole('button', {name: 'Load previous page'}));
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(thirdLink).toBeVisible();
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({from: z.literal(0), limit: z.literal(50)})}),
				successResponse: paginatedItemsResponse(0),
				failureResponse: ITEMS_LOAD_ERROR,
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(firstLink).toBeVisible();
		await expect.element(secondLink).toBeVisible();
		await expect.element(thirdLink).not.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should refresh the whole window after retrying a failed page once settlement happened during the error', async ({
		worker,
	}) => {
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(0), once: true}));

		const screen = await renderPaginationHarness();
		await expect.element(screen.getByRole('link', {name: 'View process instance 22517998136850'})).toBeVisible();
		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: ITEMS_LOAD_ERROR, once: true}));
		await userEvent.click(screen.getByRole('button', {name: 'Load next page'}));
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Settle'}));
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({from: z.literal(50), limit: z.literal(50)})}),
				successResponse: paginatedItemsResponse(50),
				failureResponse: ITEMS_LOAD_ERROR,
				once: true,
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(7), once: true}),
			mockQueryBatchOperationItemsEndpoint({successResponse: paginatedItemsResponse(50), once: true}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Retry'}));

		await expect.element(screen.getByRole('link', {name: 'View process instance 22517998136857'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View process instance 225179981368550'})).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: 'View process instance 22517998136850'}))
			.not.toBeInTheDocument();
	});

	it('should show a new loading state rather than cached rows when the operation key changes', async ({worker}) => {
		const nextKey = 'migrate-operation-456';
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '2251799813685250'})],
					}),
				),
				once: true,
			}),
		);

		function Harness() {
			const [key, setKey] = useState(BATCH_OPERATION_KEY);
			return (
				<>
					<button type="button" onClick={() => setKey(nextKey)}>
						Change operation
					</button>
					<BatchItemsTable batchOperationKey={key} batchOperationType="MIGRATE_PROCESS_INSTANCE" />
				</>
			);
		}

		const screen = await renderWithRouter(Harness, {path: BATCH_OPERATION_LIST_PATH});
		const oldLink = screen.getByRole('link', {name: 'View process instance 2251799813685250'});
		await expect.element(oldLink).toBeVisible();
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '2251799813685251'})],
					}),
				),
				delay: 'infinite',
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Change operation'}));

		await expect.element(screen.getByTestId('batch-items-table')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(oldLink).not.toBeInTheDocument();
		await expect.element(screen.getByText('No items found')).not.toBeInTheDocument();
	});

	it.for([
		{basepath: '', expectedPathPrefix: ''},
		{basepath: '/camunda', expectedPathPrefix: '/camunda'},
	])(
		'should render a process instance key column with a link for a non-completed item at basepath "$basepath"',
		async ({basepath, expectedPathPrefix}, {worker}) => {
			worker.use(
				mockQueryBatchOperationItemsEndpoint({
					successResponse: HttpResponse.json(
						createQueryBatchOperationItemsResponse({
							items: [createBatchOperationItem({state: 'FAILED', processInstanceKey: '2251799813685250'})],
							page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
						}),
					),
				}),
			);

			const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE', basepath);

			const link = screen.getByRole('link', {name: 'View process instance 2251799813685250'});
			await expect.element(link).toBeVisible();
			await expect.element(link).toHaveAttribute('href', `${expectedPathPrefix}/operate/processes/2251799813685250`);
		},
	);

	it('should still render the process instance link for a completed item of most operation types', async ({worker}) => {
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({state: 'COMPLETED', processInstanceKey: '2251799813685250'})],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('CANCEL_PROCESS_INSTANCE');

		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'})).toBeVisible();
	});

	it.for([
		{basepath: '', expectedPathPrefix: ''},
		{basepath: '/camunda', expectedPathPrefix: '/camunda'},
	])(
		'should render a process instance link for a non-completed process instance deletion item at basepath "$basepath"',
		async ({basepath, expectedPathPrefix}, {worker}) => {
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
							page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
						}),
					),
				}),
			);

			const screen = await renderBatchItemsTable('DELETE_PROCESS_INSTANCE', basepath);

			await expect
				.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'}))
				.toHaveAttribute('href', `${expectedPathPrefix}/operate/processes/2251799813685250`);
		},
	);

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
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('DELETE_PROCESS_INSTANCE');

		await expect.element(screen.getByText('2251799813685250')).toBeVisible();
		await expect.element(screen.getByRole('link')).not.toBeInTheDocument();
	});

	it('should render the decision instance key as plain text for a decision instance deletion operation', async ({
		worker,
	}) => {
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
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('DELETE_DECISION_INSTANCE');

		await expect.element(screen.getByRole('columnheader', {name: 'Decision instance key'})).toBeVisible();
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
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderBatchItemsTable('RESOLVE_INCIDENT');

		await expect.element(screen.getByRole('columnheader', {name: 'Incident key'})).toBeVisible();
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
		await expect
			.element(screen.getByRole('button', {name: 'Show failure details for item completed-item'}))
			.not.toBeInTheDocument();

		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for item failed-item'}));

		await expect.element(screen.getByText('Failure reason: Something went wrong')).toBeVisible();
	});
});
