/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {Toaster, toast} from '@camunda/design-system';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {cleanup, render} from 'vitest-browser-react';
import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {
	mockCreateGlobalTaskListenerEndpoint,
	mockSearchGlobalTaskListenersEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createGlobalTaskListener} from '#/shared-test-modules/api-mocks/global-task-listeners';
import {AddGlobalTaskListenerModal} from './AddGlobalTaskListenerModal';

function getWrapper() {
	const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});

	const Wrapper: React.FC<{children: React.ReactNode}> = ({children}) => (
		<QueryClientProvider client={queryClient}>
			{children}
			<Toaster />
		</QueryClientProvider>
	);

	return Wrapper;
}

describe('<AddGlobalTaskListenerModal />', () => {
	afterEach(async () => {
		vi.useRealTimers();
		await cleanup();
		toast.dismiss();
	});

	it('should create a global task listener with the entered values', async ({worker}) => {
		const mockOnClose = vi.fn();
		const createdGlobalTaskListener = createGlobalTaskListener({id: 'my-listener', type: 'my-type'});
		worker.use(
			mockCreateGlobalTaskListenerEndpoint({
				schema: z.object({id: z.literal('my-listener'), type: z.literal('my-type')}),
				successResponse: HttpResponse.json(createdGlobalTaskListener, {status: 201}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockSearchGlobalTaskListenersEndpoint({
				successResponse: HttpResponse.json({items: [createdGlobalTaskListener], page: {totalItems: 1}}),
			}),
		);

		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={mockOnClose} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'my-listener');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'my-type');
		await userEvent.click(screen.getByRole('combobox', {name: 'Event types'}));
		await userEvent.click(screen.getByRole('option', {name: 'Creating'}));
		await userEvent.keyboard('{Escape}');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect.poll(() => mockOnClose).toHaveBeenCalledOnce();
	});

	it('should show validation errors when submitting with empty fields', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect
			.element(screen.getByRole('textbox', {name: 'Task listener ID'}))
			.toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByRole('textbox', {name: 'Listener type'})).toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByText('At least one event type is required')).toBeVisible();
	});

	it('should show a validation error for an invalid listener type', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'my-listener');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'invalid type!');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect
			.element(
				screen.getByText(
					'Please enter a valid listener type: up to 256 characters, using only letters, numbers, and _ ~ @ . + -',
				),
			)
			.toBeVisible();
	});

	it('should show a validation error for an invalid listener ID', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'invalid id!');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'my-type');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect
			.element(
				screen.getByText(
					'Please enter a valid listener ID: up to 256 characters, using only letters, numbers, and _ ~ @ . + -',
				),
			)
			.toBeVisible();
	});

	it('should validate the listener ID against the configured pattern', async () => {
		// given
		const screen = await render(<AddGlobalTaskListenerModal idPattern="^[a-z]+$" isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		// when
		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'listener1');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'mytype');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		// then
		await expect
			.element(
				screen.getByText(
					'Must be at most 256 characters and match the ID pattern configured for this cluster: ^[a-z]+$',
				),
			)
			.toBeVisible();
	});

	it('should show validation errors for decimal retries and priority', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('spinbutton', {name: 'Retries'}), '1.5');
		await userEvent.fill(screen.getByRole('spinbutton', {name: 'Priority'}), '2.5');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect.element(screen.getByText('Retries must be a whole number of at least 1')).toBeVisible();
		await expect.element(screen.getByText('Priority must be a whole number, 0 or higher')).toBeVisible();
	});

	it('should show a generic error toast when the create request fails', async ({worker}) => {
		worker.use(
			mockCreateGlobalTaskListenerEndpoint({
				schema: z.object({id: z.literal('will-not-match')}),
				successResponse: HttpResponse.json({}),
				failureResponse: HttpResponse.json(
					{
						type: 'about:blank',
						title: 'INVALID_ARGUMENT',
						status: 400,
						detail: 'Invalid request to create global task listeners',
						instance: '/v2/test',
					},
					{status: 400},
				),
			}),
		);

		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'my-listener');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'my-type');
		await userEvent.click(screen.getByRole('combobox', {name: 'Event types'}));
		await userEvent.click(screen.getByRole('option', {name: 'Creating'}));
		await userEvent.keyboard('{Escape}');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect.element(screen.getByText('Failed to create global task listener')).toBeVisible();
		await expect.element(screen.getByText('Invalid request to create global task listeners')).toBeVisible();
	});

	it('should show an inline error when the listener ID already exists', async ({worker}) => {
		worker.use(
			mockCreateGlobalTaskListenerEndpoint({
				schema: z.object({id: z.literal('will-not-match')}),
				successResponse: HttpResponse.json({}),
				failureResponse: HttpResponse.json(
					{
						type: 'about:blank',
						title: 'ALREADY_EXISTS',
						status: 409,
						detail:
							"Expected a global user task listener with id 'my-listener' to not exist, but a listener with the same id was found",
						instance: '/v2/test',
					},
					{status: 409},
				),
			}),
		);

		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'my-listener');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'my-type');
		await userEvent.click(screen.getByRole('combobox', {name: 'Event types'}));
		await userEvent.click(screen.getByRole('option', {name: 'Creating'}));
		await userEvent.keyboard('{Escape}');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect.element(screen.getByText('A global task listener with this ID already exists')).toBeVisible();
		await expect.element(screen.getByText('Failed to create global task listener')).not.toBeInTheDocument();
	});

	it('should show an inline error when the duplicate response has no problem detail body', async ({worker}) => {
		worker.use(
			mockCreateGlobalTaskListenerEndpoint({
				schema: z.object({id: z.literal('will-not-match')}),
				successResponse: HttpResponse.json({}),
				failureResponse: new HttpResponse(null, {status: 409}),
			}),
		);

		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'my-listener');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'my-type');
		await userEvent.click(screen.getByRole('combobox', {name: 'Event types'}));
		await userEvent.click(screen.getByRole('option', {name: 'Creating'}));
		await userEvent.keyboard('{Escape}');
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		await expect.element(screen.getByText('A global task listener with this ID already exists')).toBeVisible();
		await expect.element(screen.getByText('Failed to create global task listener')).not.toBeInTheDocument();
	});

	it('should show a validation error for an invalid listener ID on blur', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'invalid!!%');
		await userEvent.tab();

		await expect
			.element(screen.getByRole('textbox', {name: 'Task listener ID'}))
			.toHaveAttribute('aria-invalid', 'true');
	});

	it('should show a validation error for an invalid listener type on blur', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'invalid!!%');
		await userEvent.tab();

		await expect.element(screen.getByRole('textbox', {name: 'Listener type'})).toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByText(/^Please enter a valid listener type/)).toBeVisible();
	});

	it('should show a validation error for invalid retries on blur', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('spinbutton', {name: 'Retries'}), '0');
		await userEvent.tab();

		await expect.element(screen.getByRole('spinbutton', {name: 'Retries'})).toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByText('Retries must be a whole number of at least 1')).toBeVisible();
	});

	it('should show a validation error for invalid priority on blur', async () => {
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('spinbutton', {name: 'Priority'}), '-1');
		await userEvent.tab();

		await expect.element(screen.getByRole('spinbutton', {name: 'Priority'})).toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByText('Priority must be a whole number, 0 or higher')).toBeVisible();
	});

	it('should warn when a created global task listener cannot be confirmed on the server', async ({worker}) => {
		// given
		worker.use(
			mockCreateGlobalTaskListenerEndpoint({
				successResponse: HttpResponse.json(createGlobalTaskListener({id: 'my-listener', type: 'my-type'}), {
					status: 201,
				}),
			}),
			mockSearchGlobalTaskListenersEndpoint({successResponse: HttpResponse.json({}, {status: 503})}),
		);
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		// when
		await userEvent.fill(screen.getByRole('textbox', {name: 'Task listener ID'}), 'my-listener');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Listener type'}), 'my-type');
		await userEvent.click(screen.getByRole('combobox', {name: 'Event types'}));
		await userEvent.click(screen.getByRole('option', {name: 'Creating'}));
		await userEvent.keyboard('{Escape}');
		vi.useFakeTimers();
		await userEvent.click(screen.getByRole('button', {name: 'Create'}));

		// then
		await expect.element(screen.getByText('Global task listener created')).toBeVisible();
		await expect
			.poll(async () => {
				await vi.advanceTimersByTimeAsync(1000);
				return screen.getByText("Couldn't confirm the change took effect");
			})
			.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't confirm the change took effect")).toBeVisible();
		await expect.element(screen.getByText('Refresh the page to see the latest state.')).toBeVisible();
	});

	it('should call onClose when cancelled', async () => {
		const mockOnClose = vi.fn();
		const screen = await render(<AddGlobalTaskListenerModal idPattern={null} isOpen onClose={mockOnClose} />, {
			wrapper: getWrapper(),
		});

		await userEvent.click(screen.getByRole('button', {name: 'Cancel'}).last());

		expect(mockOnClose).toHaveBeenCalledOnce();
	});
});
