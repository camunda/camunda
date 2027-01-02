/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	Outlet,
	RouterProvider,
	createMemoryHistory,
	createRootRoute,
	createRoute,
	createRouter,
} from '@tanstack/react-router';
import {render} from 'vitest-browser-react';
import {describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {TruncatedVariableError} from '#/shared/errors';
import {TaskDetailsTaskErrorPage} from './TaskDetailsTaskErrorPage';

function networkError() {
	return {variant: 'network-error', response: null, networkError: new Error('Failed to fetch')} as unknown as Error;
}

describe('<TaskDetailsTaskErrorPage />', () => {
	it('should display an error message and retry button when variables fail to load', async () => {
		const screen = await renderWithRouter(
			() => <TaskDetailsTaskErrorPage error={networkError()} info={{componentStack: ''}} reset={vi.fn()} />,
			{path: '/tasklist/$userTaskKey', initialEntry: '/tasklist/2251799813685281'},
		);

		await expect.element(screen.getByText('Something went wrong')).toBeVisible();
		await expect.element(screen.getByText(/couldn't fetch the task variables/i)).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Try again'})).toBeVisible();
	});

	it('should re-run the failed route loader and render task content after clicking Try again', async () => {
		let attempts = 0;
		const fetchVariables = vi.fn(async () => {
			attempts += 1;
			if (attempts === 1) {
				throw {
					variant: 'failed-response',
					response: new Response(null, {status: 500}),
					networkError: null,
				};
			}
			return {items: [{name: 'orderId', value: '"42"'}]};
		});

		const rootRoute = createRootRoute({
			component: () => <Outlet />,
		});
		const taskRoute = createRoute({
			getParentRoute: () => rootRoute,
			path: '/tasklist/$userTaskKey',
			loader: fetchVariables,
			errorComponent: TaskDetailsTaskErrorPage,
			component: () => <div data-testid="task-content">Task loaded</div>,
		});
		const router = createRouter({
			routeTree: rootRoute.addChildren([taskRoute]),
			history: createMemoryHistory({initialEntries: ['/tasklist/2251799813685281']}),
			defaultPendingMinMs: 0,
		});

		await router.load();
		const screen = await render(<RouterProvider router={router} />);

		await expect.element(screen.getByText(/couldn't fetch the task variables/i)).toBeVisible();
		expect(fetchVariables).toHaveBeenCalledTimes(1);

		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByTestId('task-content')).toBeVisible();
		expect(fetchVariables).toHaveBeenCalledTimes(2);
	});

	it('should hide Try again when variables are truncated', async () => {
		const screen = await renderWithRouter(
			() => <TaskDetailsTaskErrorPage error={new TruncatedVariableError()} info={{componentStack: ''}} reset={vi.fn()} />,
			{path: '/tasklist/$userTaskKey', initialEntry: '/tasklist/2251799813685281'},
		);

		await expect.element(screen.getByText('Variables are too large')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Try again'})).not.toBeInTheDocument();
	});
});
