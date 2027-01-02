/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {renderWithRouter} from '#/vitest-modules/render-with-router';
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

	it('should reset the error boundary and invalidate the router when clicking Try again', async () => {
		const reset = vi.fn();
		const screen = await renderWithRouter(
			() => <TaskDetailsTaskErrorPage error={networkError()} info={{componentStack: ''}} reset={reset} />,
			{path: '/tasklist/$userTaskKey', initialEntry: '/tasklist/2251799813685281'},
		);
		const invalidateSpy = vi.spyOn(screen.router, 'invalidate');

		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		expect(reset).toHaveBeenCalledOnce();
		expect(invalidateSpy).toHaveBeenCalledOnce();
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
