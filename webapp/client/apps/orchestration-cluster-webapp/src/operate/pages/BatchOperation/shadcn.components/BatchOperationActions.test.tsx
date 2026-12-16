/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect, vi} from 'vitest';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {
	Outlet,
	RouterProvider,
	createMemoryHistory,
	createRootRouteWithContext,
	createRoute,
	createRouter,
} from '@tanstack/react-router';
import {HttpResponse} from 'msw';
import {render} from 'vitest-browser-react';
import {userEvent} from 'vitest/browser';
import {TooltipProvider, Toaster} from '@camunda/design-system';
import {it} from '#/vitest-modules/test-extend';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {
	mockGetBatchOperationEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockSuspendBatchOperationEndpoint,
	mockResumeBatchOperationEndpoint,
	mockCancelBatchOperationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createBatchOperation,
	createQueryBatchOperationItemsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {BatchOperation} from './BatchOperation';

const BATCH_OPERATION_KEY = 'batch-op-1';

type State = NonNullable<NonNullable<Parameters<typeof createBatchOperation>[0]>['state']>;

function mockBatchOperation(state: State, options?: {once?: boolean; delay?: 'infinite'}) {
	return mockGetBatchOperationEndpoint({
		successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state})),
		...options,
	});
}

const BATCH_OPERATIONS_PATH = '/operate/batch-operations';
const PENDING_SUSPEND_STORAGE_KEY = `batchOperationPendingAction:${BATCH_OPERATION_KEY}:suspend`;

const UNCONFIRMED_TITLE = "Couldn't confirm batch operation status";
const UNCONFIRMED_SUBTITLE = 'The action was sent. Refresh the page to see its current state.';
const FORBIDDEN_TITLE = "You don't have permission to perform this operation";
const FORBIDDEN_SUBTITLE = 'Contact the administrator if you need access.';
const NOT_FOUND_SUBTITLE = 'Batch operation not found. It may have already completed or failed.';

function problemResponse(status: number) {
	return HttpResponse.json(createProblemDetails({status}), {status});
}

function noContentResponse() {
	return new HttpResponse(null, {status: 204});
}

function newQueryClient() {
	return new QueryClient({defaultOptions: {queries: {retry: false}}});
}

function mockItemsEndpoint() {
	return mockQueryBatchOperationItemsEndpoint({
		successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
	});
}

async function renderPage(queryClient = newQueryClient()) {
	const rootRoute = createRootRouteWithContext<{queryClient: QueryClient}>()({component: () => <Outlet />});
	const testRoute = createRoute({
		getParentRoute: () => rootRoute,
		path: '/operate/batch-operations/$batchOperationKey',
		component: () => <BatchOperation batchOperationKey={BATCH_OPERATION_KEY} />,
	});
	const router = createRouter({
		routeTree: rootRoute.addChildren([testRoute]),
		history: createMemoryHistory({initialEntries: [`/operate/batch-operations/${BATCH_OPERATION_KEY}`]}),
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

	return {...screen, router, queryClient};
}

type PageScreen = Awaited<ReturnType<typeof renderPage>>;

async function openCancelMenu(screen: PageScreen) {
	await userEvent.click(screen.getByRole('button', {name: 'More actions'}));
}

async function clickCancel(screen: PageScreen) {
	await openCancelMenu(screen);
	await userEvent.click(screen.getByRole('menuitem', {name: 'Cancel'}));
}

function useFakeTimersWithRealClock() {
	vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true});
}

function pollWhileAdvancing(locator: {elements: () => unknown[]}) {
	return expect.poll(
		async () => {
			await vi.advanceTimersByTimeAsync(1000);
			return locator.elements().length;
		},
		{timeout: 5000},
	);
}

describe('<BatchOperationActions />', () => {
	afterEach(() => {
		vi.useRealTimers();
		notificationsStore.reset();
		sessionStorage.clear();
	});

	it.for(['CREATED', 'ACTIVE'] as const)(
		'should show suspend and cancel for a %s batch operation',
		async (state, {worker}) => {
			worker.use(
				mockBatchOperation(state),
				mockQueryBatchOperationItemsEndpoint({
					successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				}),
			);

			const screen = await renderPage();

			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'More actions'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).not.toBeInTheDocument();
		},
	);

	it('should show resume and cancel for a suspended batch operation', async ({worker}) => {
		worker.use(
			mockBatchOperation('SUSPENDED'),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'More actions'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Suspend'})).not.toBeInTheDocument();
	});

	it.for(['COMPLETED', 'PARTIALLY_COMPLETED', 'FAILED', 'CANCELED'] as const)(
		'should show no actions for a %s batch operation',
		async (state, {worker}) => {
			worker.use(
				mockBatchOperation(state),
				mockQueryBatchOperationItemsEndpoint({
					successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				}),
			);

			const screen = await renderPage();

			await expect.element(screen.getByRole('status', {name: /Batch operation status/})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'More actions'})).not.toBeInTheDocument();
		},
	);

	it('should disable the suspend button until the batch operation is suspended', async ({worker}) => {
		worker.use(
			mockSuspendBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockBatchOperation('ACTIVE', {once: true}),
			mockBatchOperation('SUSPENDED', {delay: 'infinite'}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderPage();
		await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeEnabled();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));

		await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeDisabled();
		worker.use(mockBatchOperation('SUSPENDED'));
		await vi.advanceTimersByTimeAsync(11_000);
		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
	});

	it('should suspend an active batch operation', async ({worker}) => {
		worker.use(
			mockSuspendBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockBatchOperation('ACTIVE', {once: true}),
			mockBatchOperation('SUSPENDED'),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderPage();
		await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));

		await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeVisible();
		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Suspend'})).not.toBeInTheDocument();
	});

	it('should resume a suspended batch operation', async ({worker}) => {
		worker.use(
			mockResumeBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockBatchOperation('SUSPENDED', {once: true}),
			mockBatchOperation('ACTIVE'),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderPage();
		await userEvent.click(screen.getByRole('button', {name: 'Resume'}));

		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Active'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Resume'})).not.toBeInTheDocument();
	});

	it('should cancel a batch operation from the overflow menu', async ({worker}) => {
		worker.use(
			mockCancelBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockBatchOperation('ACTIVE', {once: true}),
			mockBatchOperation('CANCELED'),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
			}),
		);

		const screen = await renderPage();
		await userEvent.click(screen.getByRole('button', {name: 'More actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Cancel'}));

		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Canceled'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'More actions'})).not.toBeInTheDocument();
	});

	describe('convergence', () => {
		it('should resume without requiring the intermediate ACTIVE state to be observed', async ({worker}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockResumeBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('SUSPENDED', {once: true}),
				mockBatchOperation('SUSPENDED', {delay: 'infinite'}),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Resume'}));
			await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeDisabled();

			worker.use(mockBatchOperation('COMPLETED'));
			await vi.advanceTimersByTimeAsync(11_000);

			await expect.element(screen.getByRole('status', {name: 'Batch operation status: Completed'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'More actions'})).not.toBeInTheDocument();
			await expect.element(screen.getByText(UNCONFIRMED_TITLE)).not.toBeInTheDocument();
		});

		it('should not treat a stale CREATED read as resume having converged', async ({worker}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockResumeBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('SUSPENDED', {once: true}),
				mockBatchOperation('CREATED'),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Resume'}));

			await pollWhileAdvancing(screen.getByText(UNCONFIRMED_TITLE)).toBe(1);
			await expect.element(screen.getByText(UNCONFIRMED_SUBTITLE)).toBeVisible();
			await expect.element(screen.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeEnabled();
		});

		it('should cancel and converge on a partial-completion outcome without waiting for CANCELED', async ({worker}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockCancelBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('ACTIVE', {once: true}),
				mockBatchOperation('ACTIVE', {delay: 'infinite'}),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await clickCancel(screen);
			await openCancelMenu(screen);
			await expect.element(screen.getByRole('menuitem', {name: 'Cancel'})).toHaveAttribute('aria-disabled', 'true');

			worker.use(mockBatchOperation('PARTIALLY_COMPLETED'));
			await vi.advanceTimersByTimeAsync(11_000);

			await expect
				.element(screen.getByRole('status', {name: 'Batch operation status: Partially completed'}))
				.toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'More actions'})).not.toBeInTheDocument();
			await expect.element(screen.getByText(UNCONFIRMED_TITLE)).not.toBeInTheDocument();
		});

		it('should recover from a transient polling failure and still converge', async ({worker}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('ACTIVE', {once: true}),
				mockGetBatchOperationEndpoint({successResponse: problemResponse(503), once: true}),
				mockBatchOperation('SUSPENDED'),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeDisabled();
			await vi.advanceTimersByTimeAsync(2000);

			await expect.element(screen.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeEnabled();
			await expect.element(screen.getByText(UNCONFIRMED_TITLE)).not.toBeInTheDocument();
		});

		it('should warn that status is unconfirmed when polling fails persistently after a successful action', async ({
			worker,
		}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('ACTIVE', {once: true}),
				mockGetBatchOperationEndpoint({successResponse: problemResponse(500)}),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeDisabled();

			await pollWhileAdvancing(screen.getByText(UNCONFIRMED_TITLE)).toBe(1);
			await expect.element(screen.getByText(UNCONFIRMED_SUBTITLE)).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeEnabled();
		});

		it('should warn that status is unconfirmed rather than claim failure when the action request times out', async ({
			worker,
		}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse(), delay: 'infinite'}),
				mockBatchOperation('ACTIVE'),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeDisabled();
			await vi.advanceTimersByTimeAsync(10_000);

			await expect.element(screen.getByText(UNCONFIRMED_TITLE)).toBeVisible();
			await expect.element(screen.getByText(UNCONFIRMED_SUBTITLE)).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeEnabled();
		});
	});

	describe('failures', () => {
		it('should show a permission warning and keep the button usable when suspending is forbidden', async ({worker}) => {
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: problemResponse(403)}),
				mockBatchOperation('ACTIVE'),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));

			await expect.element(screen.getByText(FORBIDDEN_TITLE)).toBeVisible();
			await expect.element(screen.getByText(FORBIDDEN_SUBTITLE)).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeEnabled();
		});

		it('should show a permission warning without waiting out the poll when the confirming read is forbidden', async ({
			worker,
		}) => {
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('ACTIVE', {once: true}),
				mockGetBatchOperationEndpoint({successResponse: problemResponse(403)}),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));

			await expect.element(screen.getByText(FORBIDDEN_TITLE), {timeout: 750}).toBeVisible();
			await expect.element(screen.getByText(FORBIDDEN_SUBTITLE)).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeEnabled();
		});

		it('should notify and stay on the page when the action request finds the batch operation already gone', async ({
			worker,
		}) => {
			worker.use(
				mockResumeBatchOperationEndpoint({successResponse: problemResponse(404)}),
				mockBatchOperation('SUSPENDED'),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Resume'}));

			await expect.element(screen.getByText('Operation cannot be resumed')).toBeVisible();
			await expect.element(screen.getByText(NOT_FOUND_SUBTITLE)).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeEnabled();
		});

		it('should show a generic error notification without a subtitle for other cancel failures', async ({worker}) => {
			worker.use(
				mockCancelBatchOperationEndpoint({successResponse: problemResponse(500)}),
				mockBatchOperation('ACTIVE'),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await clickCancel(screen);

			await expect.element(screen.getByText('Operation cannot be canceled')).toBeVisible();
			await expect.element(screen.getByText(NOT_FOUND_SUBTITLE)).not.toBeInTheDocument();
		});

		it('should notify and redirect immediately when the poll discovers the batch operation is gone', async ({
			worker,
		}) => {
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('ACTIVE', {once: true}),
				mockGetBatchOperationEndpoint({successResponse: problemResponse(404)}),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await userEvent.click(screen.getByRole('button', {name: 'Suspend'}));

			await expect.element(screen.getByText(`Couldn't find batch operation ${BATCH_OPERATION_KEY}`)).toBeVisible();
			await expect.poll(() => screen.router.state.location.pathname).toBe(BATCH_OPERATIONS_PATH);
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).not.toBeInTheDocument();
		});
	});

	describe('pending actions across remounts', () => {
		it('should keep a control disabled across a remount while its action is still converging', async ({worker}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockBatchOperation('ACTIVE', {once: true}),
				mockBatchOperation('ACTIVE', {delay: 'infinite'}),
				mockItemsEndpoint(),
			);

			const firstRender = await renderPage();
			await userEvent.click(firstRender.getByRole('button', {name: 'Suspend'}));
			await expect.element(firstRender.getByRole('button', {name: 'Suspend'})).toBeDisabled();
			await firstRender.unmount();

			const secondRender = await renderPage(firstRender.queryClient);
			await expect.element(secondRender.getByRole('button', {name: 'Suspend'})).toBeDisabled();

			worker.use(mockBatchOperation('SUSPENDED'));
			await vi.advanceTimersByTimeAsync(11_000);

			await expect.element(secondRender.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
			await expect.element(secondRender.getByRole('button', {name: 'Resume'})).toBeEnabled();
		});

		it('should track two concurrently pending actions independently across a remount', async ({worker}) => {
			useFakeTimersWithRealClock();
			worker.use(
				mockSuspendBatchOperationEndpoint({successResponse: noContentResponse()}),
				mockCancelBatchOperationEndpoint({successResponse: noContentResponse(), delay: 'infinite'}),
				mockBatchOperation('ACTIVE'),
				mockItemsEndpoint(),
			);

			const firstRender = await renderPage();
			await userEvent.click(firstRender.getByRole('button', {name: 'Suspend'}));
			await clickCancel(firstRender);
			await firstRender.unmount();

			const secondRender = await renderPage(firstRender.queryClient);
			await expect.element(secondRender.getByRole('button', {name: 'Suspend'})).toBeDisabled();
			await openCancelMenu(secondRender);
			await expect
				.element(secondRender.getByRole('menuitem', {name: 'Cancel'}))
				.toHaveAttribute('aria-disabled', 'true');
			await userEvent.keyboard('{Escape}');

			worker.use(mockBatchOperation('SUSPENDED'));
			await vi.advanceTimersByTimeAsync(2000);

			await expect.element(secondRender.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
			await expect.element(secondRender.getByRole('button', {name: 'Resume'})).toBeEnabled();
			await openCancelMenu(secondRender);
			await expect
				.element(secondRender.getByRole('menuitem', {name: 'Cancel'}))
				.toHaveAttribute('aria-disabled', 'true');

			await vi.advanceTimersByTimeAsync(10_000);

			await expect.element(secondRender.getByRole('menuitem', {name: 'Cancel'})).not.toHaveAttribute('aria-disabled');
		});

		it('should keep a control disabled across a hard refresh, not just an in-app remount', async ({worker}) => {
			useFakeTimersWithRealClock();
			sessionStorage.setItem(PENDING_SUSPEND_STORAGE_KEY, String(Date.now() + 60_000));
			worker.use(
				mockBatchOperation('ACTIVE', {once: true}),
				mockBatchOperation('ACTIVE', {delay: 'infinite'}),
				mockItemsEndpoint(),
			);

			const screen = await renderPage();
			await expect.element(screen.getByRole('button', {name: 'Suspend'})).toBeDisabled();

			worker.use(mockBatchOperation('SUSPENDED'));
			await vi.advanceTimersByTimeAsync(11_000);

			await expect.element(screen.getByRole('status', {name: 'Batch operation status: Suspended'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Resume'})).toBeEnabled();
		});
	});
});
