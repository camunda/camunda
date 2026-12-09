/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect} from 'vitest';
import {render} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import {TooltipProvider, Toaster} from '@camunda/design-system';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {
	Outlet,
	RouterProvider,
	createMemoryHistory,
	createRootRouteWithContext,
	createRoute,
	createRouter,
} from '@tanstack/react-router';
import {z} from 'zod';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {
	mockGetBatchOperationEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryBatchOperationsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createBatchOperation,
	createBatchOperationItem,
	createQueryBatchOperationItemsResponse,
	createQueryBatchOperationsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {BatchOperations} from '#/operate/pages/BatchOperations/shadcn.components/BatchOperations';
import {BatchOperation, BatchOperationSkeleton} from './BatchOperation';

const BATCH_OPERATION_KEY = 'migrate-operation-123';
const OTHER_BATCH_OPERATION_KEY = 'other-operation-456';
const BATCH_OPERATIONS_PATH = '/operate/batch-operations';

const EMPTY_ITEMS_RESPONSE = HttpResponse.json(createQueryBatchOperationItemsResponse());

async function renderPage({
	initialEntry = `/operate/batch-operations/${BATCH_OPERATION_KEY}`,
	withListRoute = false,
}: {
	initialEntry?: string;
	withListRoute?: boolean;
} = {}) {
	const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});
	const rootRoute = createRootRouteWithContext<{queryClient: QueryClient}>()({component: () => <Outlet />});
	const listRoute = createRoute({
		getParentRoute: () => rootRoute,
		path: BATCH_OPERATIONS_PATH,
		component: () => <BatchOperations page={1} pageSize={20} sort="endDate+DESC" />,
	});
	const testRoute = createRoute({
		getParentRoute: () => rootRoute,
		path: '/operate/batch-operations/$batchOperationKey',
		component: BatchOperationRoute,
	});

	function BatchOperationRoute() {
		const {batchOperationKey} = testRoute.useParams();

		return <BatchOperation batchOperationKey={batchOperationKey} />;
	}

	const router = createRouter({
		routeTree: rootRoute.addChildren(withListRoute ? [listRoute, testRoute] : [testRoute]),
		history: createMemoryHistory({initialEntries: [initialEntry]}),
		defaultPendingMinMs: 0,
		defaultNotFoundComponent: () => null,
		context: {queryClient},
	});

	await router.load();

	const screen = await render(
		<TooltipProvider>
			<QueryClientProvider client={queryClient}>
				<RouterProvider router={router} />
				<Notifications />
				<Toaster />
			</QueryClientProvider>
		</TooltipProvider>,
	);

	return {...screen, router};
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

	it('should show an error alert when the batch operation fails to load', async ({worker}) => {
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
		await expect.element(screen.getByRole('link', {name: 'Learn more about permissions'})).toBeVisible();
	});

	it('should leave the page and show a not-found notification when the batch operation is not found', async ({
		worker,
	}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 404}), {status: 404}),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_ITEMS_RESPONSE}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`)).toBeVisible();
		await expect.element(screen.getByText('Summary of items')).not.toBeInTheDocument();
		await expect.element(screen.getByText('Failed to load batch operation details')).not.toBeInTheDocument();
	});

	it('should render the batch operation normally when a later read succeeds', async ({worker}) => {
		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 404}), {status: 404}),
				once: true,
			}),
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
		const firstVisit = await renderPage();
		await expect.element(firstVisit.getByText(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`)).toBeVisible();
		await firstVisit.unmount();

		const secondVisit = await renderPage();
		await expect.element(secondVisit.getByRole('heading', {name: 'Migrate Process Instance'})).toBeVisible();
		await expect.element(secondVisit.getByText('Summary of items')).toBeVisible();
		await expect.element(secondVisit.getByText(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`)).toBeVisible();
		await expect
			.poll(() => secondVisit.getByText(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`).elements().length)
			.toBe(1);
	});

	it('should show loading instead of cached rows when opening another batch operation from the list', async ({
		worker,
	}) => {
		worker.use(
			mockQueryBatchOperationsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationsResponse({
						items: [
							createBatchOperation({
								batchOperationKey: BATCH_OPERATION_KEY,
								batchOperationType: 'CANCEL_PROCESS_INSTANCE',
							}),
							createBatchOperation({
								batchOperationKey: OTHER_BATCH_OPERATION_KEY,
								batchOperationType: 'RESOLVE_INCIDENT',
							}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({
						batchOperationKey: BATCH_OPERATION_KEY,
						batchOperationType: 'CANCEL_PROCESS_INSTANCE',
					}),
				),
				once: true,
			}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({
						batchOperationKey: OTHER_BATCH_OPERATION_KEY,
						batchOperationType: 'RESOLVE_INCIDENT',
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({filter: z.object({batchOperationKey: z.literal(BATCH_OPERATION_KEY)})}),
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '2251799813685250'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({filter: z.object({batchOperationKey: z.literal(OTHER_BATCH_OPERATION_KEY)})}),
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				failureResponse: new HttpResponse(null, {status: 400}),
				delay: 'infinite',
			}),
		);

		const screen = await renderPage({initialEntry: BATCH_OPERATIONS_PATH, withListRoute: true});
		await userEvent.click(screen.getByRole('link', {name: 'Cancel Process Instance'}));
		await expect.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Back to batch operations'}));
		await userEvent.click(screen.getByRole('link', {name: 'Resolve Incident'}));

		await expect.element(screen.getByRole('heading', {name: 'Resolve Incident'})).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'}))
			.not.toBeInTheDocument();
		await expect.element(screen.getByText('No items yet')).not.toBeInTheDocument();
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
