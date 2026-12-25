/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup, render} from 'vitest-browser-react';
import {
	Link,
	Outlet,
	RouterProvider,
	createMemoryHistory,
	createRootRouteWithContext,
	createRoute,
	createRouter,
} from '@tanstack/react-router';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {HttpResponse} from 'msw';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {mockGetProcessInstanceWaitStateStatisticsEndpoint} from '#/shared-test-modules/mock-handlers';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {storeSessionState} from '#/shared/browser-storage/session-storage';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {ProcessInstanceDefaultTabRedirect} from './ProcessInstanceDefaultTabRedirect';
import {ProcessInstanceContext} from './useProcessInstancePage';
import {ProcessInstancePageProvider} from './ProcessInstancePageProvider';
import {ProcessInstanceTabs} from './ProcessInstanceTabs';

beforeEach(() => {
	storeSessionState('clientConfig', createSystemConfiguration());
});

afterEach(async () => {
	await cleanup();
	vi.useRealTimers();
});

it('should refetch failed waiting statistics on retry without polling', async ({worker}) => {
	vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
	const requests = vi.fn();
	const onRequest = ({request}: {request: Request}) => {
		if (request.url.endsWith('/statistics/wait-states')) {
			requests();
		}
	};
	worker.events.on('request:start', onRequest);

	try {
		const processInstance = createProcessInstance({state: 'ACTIVE', hasIncident: false});
		const processInstanceId = processInstance.processInstanceKey;
		worker.use(
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 503}), {status: 503}),
			}),
		);
		const screen = await renderWithRouter(
			() => (
				<ProcessInstanceContext value={{processInstanceId, processInstance, search: {}, selection: {}}}>
					<ProcessInstanceDefaultTabRedirect />
				</ProcessInstanceContext>
			),
			{
				path: '/operate/processes/$processInstanceId',
				initialEntry: `/operate/processes/${processInstanceId}?customHint=focus#diagram`,
			},
		);

		await expect.element(screen.getByRole('heading', {name: 'Something went wrong'})).toBeVisible();
		expect(screen.router.state.location.pathname).toBe(`/operate/processes/${processInstanceId}`);
		expect(requests).toHaveBeenCalledTimes(1);

		worker.use(
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [{elementId: processInstance.processDefinitionId, waitingCount: 1}],
					}),
				),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.poll(() => requests.mock.calls.length).toBe(2);
		await expect
			.poll(() => screen.router.state.location.pathname)
			.toBe(`/operate/processes/${processInstanceId}/details`);
		expect(screen.router.state.location.search).toMatchObject({customHint: 'focus'});
		expect(screen.router.state.location.hash).toBe('diagram');
		await expect.element(screen.getByRole('heading', {name: 'Something went wrong'})).not.toBeInTheDocument();
	} finally {
		worker.events.removeListener('request:start', onRequest);
	}
});

it('should not override a navigation that starts before the default tab is known', async ({worker}) => {
	const processInstance = createProcessInstance({state: 'ACTIVE', hasIncident: false});
	const processInstanceId = processInstance.processInstanceKey;
	const {readable, writable} = new TransformStream<Uint8Array>();
	worker.use(
		mockGetProcessInstanceWaitStateStatisticsEndpoint({
			successResponse: new HttpResponse(readable, {headers: {'Content-Type': 'application/json'}}),
		}),
	);
	const targetLoader = {resolve: () => {}};
	const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});
	const rootRoute = createRootRouteWithContext<{queryClient: QueryClient}>()({component: () => <Outlet />});
	const instanceRoute = createRoute({
		getParentRoute: () => rootRoute,
		path: '/operate/processes/$processInstanceId',
		component: () => (
			<ProcessInstancePageProvider processInstanceId={processInstanceId} processInstance={processInstance} search={{}}>
				<ProcessInstanceTabs isHistoryTabVisible={false} />
				<ProcessInstanceDefaultTabRedirect />
				<Link to="/operate/processes">Processes</Link>
			</ProcessInstancePageProvider>
		),
	});
	const processesRoute = createRoute({
		getParentRoute: () => rootRoute,
		path: '/operate/processes',
		loader: () =>
			new Promise<void>((resolve) => {
				targetLoader.resolve = resolve;
			}),
		component: () => <h1>Processes</h1>,
	});
	const router = createRouter({
		routeTree: rootRoute.addChildren([instanceRoute, processesRoute]),
		history: createMemoryHistory({initialEntries: [`/operate/processes/${processInstanceId}`]}),
		defaultPendingMinMs: 0,
		defaultNotFoundComponent: () => null,
		context: {queryClient},
	});
	await router.load();
	const screen = await render(
		<QueryClientProvider client={queryClient}>
			<RouterProvider router={router} />
		</QueryClientProvider>,
	);

	await userEvent.click(screen.getByRole('link', {name: 'Processes'}));

	const writer = writable.getWriter();
	await writer.write(
		new TextEncoder().encode(
			JSON.stringify(
				createPaginatedResponse({items: [{elementId: processInstance.processDefinitionId, waitingCount: 1}]}),
			),
		),
	);
	await writer.close();
	await expect.element(screen.getByRole('link', {name: 'Details'})).toBeVisible();
	targetLoader.resolve();

	await expect.element(screen.getByRole('heading', {name: 'Processes'})).toBeVisible();
	expect(router.state.location.pathname).toBe('/operate/processes');
});
