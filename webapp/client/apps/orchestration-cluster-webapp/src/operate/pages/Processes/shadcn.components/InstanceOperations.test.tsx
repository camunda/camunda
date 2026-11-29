/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect, vi} from 'vitest';
import {render} from 'vitest-browser-react';
import {userEvent} from 'vitest/browser';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {HttpResponse} from 'msw';
import {it} from '#/vitest-modules/test-extend';
import {
	mockCancelProcessInstanceEndpoint,
	mockGetBatchOperationEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceEndpoint,
	mockResolveProcessInstanceIncidentsEndpoint,
	mockResumeProcessInstanceEndpoint,
	mockSuspendProcessInstanceEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createBatchOperation} from '#/shared-test-modules/api-mocks/batch-operations';
import {Toaster, toast} from '@camunda/design-system';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {InstanceOperations} from './InstanceOperations';

const PROCESS_INSTANCE_KEY = '2251799813685249';

function renderInstanceOperations(
	processInstance: Parameters<typeof InstanceOperations>[0]['processInstance'],
	activeOperations: Parameters<typeof InstanceOperations>[0]['activeOperations'] = [],
) {
	const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});

	return render(
		<QueryClientProvider client={queryClient}>
			<div style={{width: 400}}>
				<InstanceOperations processInstance={processInstance} activeOperations={activeOperations} />
			</div>
			<Notifications />
			<Toaster />
		</QueryClientProvider>,
	);
}

describe('<InstanceOperations /> (design system)', () => {
	it.beforeEach(({worker}) => {
		worker.use(mockGetProcessInstanceCallHierarchyEndpoint({successResponse: HttpResponse.json([])}));
	});

	afterEach(() => {
		vi.useRealTimers();
		notificationsStore.reset();
		toast.dismiss();
	});

	it('should offer suspend and cancel for an active instance without an incident', async () => {
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
		);

		await expect
			.element(screen.getByRole('button', {name: `Suspend instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: `Cancel instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: `Retry instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('button', {name: `Resume instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.not.toBeInTheDocument();
	});

	it('should offer retry for an active instance with an incident', async () => {
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: true}),
		);

		await expect
			.element(screen.getByRole('button', {name: `Retry instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeVisible();
	});

	it('should offer resume and cancel for a suspended instance', async () => {
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED', hasIncident: false}),
		);

		await expect
			.element(screen.getByRole('button', {name: `Resume instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: `Cancel instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: `Suspend instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.not.toBeInTheDocument();
	});

	it.for(['COMPLETED', 'TERMINATED'] as const)('should only offer delete for a %s instance', async (state) => {
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state, hasIncident: false}),
		);

		await expect
			.element(screen.getByRole('button', {name: `Delete instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: `Cancel instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('button', {name: `Suspend instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.not.toBeInTheDocument();
	});

	it('should disable the action matching an operation that is already running', async () => {
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
			['SUSPEND_PROCESS_INSTANCE'],
		);

		await expect
			.element(screen.getByRole('button', {name: `Suspend instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeDisabled();
	});

	it('should suspend the row instance', async ({worker}) => {
		worker.use(
			mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED'}),
				),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
		);

		const suspendButton = screen.getByRole('button', {name: `Suspend instance ${PROCESS_INSTANCE_KEY}`, exact: true});
		await userEvent.tab();
		await expect.element(suspendButton).toHaveFocus();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText('Instance suspended')).toBeVisible();
	});

	it('should show "Instance resumed" once resume takes effect', async ({worker}) => {
		worker.use(
			mockResumeProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE'}),
				),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED', hasIncident: false}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText('Instance resumed')).toBeVisible();
	});

	it('should show a spinner until a suspend command takes effect', async ({worker}) => {
		worker.use(
			mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE'}),
				),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
		);
		const spinner = screen.getByText(`Instance ${PROCESS_INSTANCE_KEY} has scheduled operations`);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await expect.element(spinner).toBeInTheDocument();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED'}),
				),
			}),
		);

		await expect.element(spinner).not.toBeInTheDocument();
		await expect.element(screen.getByText('Instance suspended')).toBeVisible();
	});

	it('should show a spinner until a resume command takes effect', async ({worker}) => {
		worker.use(
			mockResumeProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED'}),
				),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED', hasIncident: false}),
		);
		const spinner = screen.getByText(`Instance ${PROCESS_INSTANCE_KEY} has scheduled operations`);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await expect.element(spinner).toBeInTheDocument();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE'}),
				),
			}),
		);

		await expect.element(spinner).not.toBeInTheDocument();
	});

	it('should notify the user when a suspend fails', async ({worker}) => {
		worker.use(
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 500, statusText: 'Internal Server Error'}),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText('Failed to suspend process instance')).toBeVisible();
		await expect.element(screen.getByText('Internal Server Error')).toBeVisible();
	});

	it('should notify the user when a resume fails', async ({worker}) => {
		worker.use(
			mockResumeProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 500, statusText: 'Internal Server Error'}),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED', hasIncident: false}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText('Failed to resume process instance')).toBeVisible();
		await expect.element(screen.getByText('Internal Server Error')).toBeVisible();
	});

	it('should warn the user when suspend is forbidden', async ({worker}) => {
		worker.use(mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 403})}));
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		await expect.element(screen.getByText('Failed to suspend process instance')).not.toBeInTheDocument();
	});

	it('should warn the user when resume is forbidden', async ({worker}) => {
		worker.use(mockResumeProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 403})}));
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED', hasIncident: false}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		await expect.element(screen.getByText('Failed to resume process instance')).not.toBeInTheDocument();
	});

	it('should fail instead of spinning forever if the target state is never observed', async ({worker}) => {
		vi.useFakeTimers({shouldAdvanceTime: true});
		worker.use(
			mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE'}),
				),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: false}),
		);
		const spinner = screen.getByText(`Instance ${PROCESS_INSTANCE_KEY} has scheduled operations`);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await expect.element(spinner).toBeInTheDocument();

		await expect
			.poll(
				async () => {
					await vi.advanceTimersByTimeAsync(1000);
					return screen.getByText('Failed to suspend process instance').elements().length;
				},
				{timeout: 30_000},
			)
			.toBeGreaterThan(0);
		await expect.element(spinner).not.toBeInTheDocument();
	}, 40_000);

	it('should wait for a suspended instance cancellation to finish', async ({worker}) => {
		worker.use(
			mockCancelProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED'}),
				),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'SUSPENDED', hasIncident: false}),
		);
		const spinner = screen.getByText(`Instance ${PROCESS_INSTANCE_KEY} has scheduled operations`);

		await userEvent.tab();
		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await userEvent.click(screen.getByRole('button', {name: 'Apply', exact: true}));
		await expect.element(spinner).toBeInTheDocument();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'TERMINATED'}),
				),
			}),
		);

		await expect.element(spinner).not.toBeInTheDocument();
	});

	it('should wait for incident retry to finish before clearing the spinner', async ({worker}) => {
		worker.use(
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json({batchOperationKey: 'batch-op-1'}),
			}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: 'batch-op-1', state: 'ACTIVE'})),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: true}),
		);
		const spinner = screen.getByText(`Instance ${PROCESS_INSTANCE_KEY} has scheduled operations`);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await expect.element(spinner).toBeInTheDocument();

		worker.use(
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: 'batch-op-1', state: 'COMPLETED'})),
			}),
		);

		await expect.element(spinner).not.toBeInTheDocument();
	});

	it('should notify the user when an incident retry fails', async ({worker}) => {
		worker.use(
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: new HttpResponse(null, {status: 500, statusText: 'Internal Server Error'}),
			}),
		);
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: true}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText('Failed to retry incidents')).toBeVisible();
		await expect.element(screen.getByText('Internal Server Error')).toBeVisible();
	});

	it('should warn the user when incident retry is forbidden', async ({worker}) => {
		worker.use(mockResolveProcessInstanceIncidentsEndpoint({successResponse: new HttpResponse(null, {status: 403})}));
		const screen = await renderInstanceOperations(
			createProcessInstance({processInstanceKey: PROCESS_INSTANCE_KEY, state: 'ACTIVE', hasIncident: true}),
		);

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		await expect.element(screen.getByText('Failed to retry incidents')).not.toBeInTheDocument();
	});
});
