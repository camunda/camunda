/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {assignTaskRequestBodySchema} from '@camunda/camunda-api-zod-schemas/8.11';
import {Toaster, TooltipProvider, toast} from '@camunda/design-system';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {cleanup, render} from 'vitest-browser-react';
import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {
	mockAssignTaskEndpoint,
	mockGetUserTaskEndpoint,
	mockUnassignTaskEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {createUserTask} from '#/shared-test-modules/api-mocks/user-tasks';
import {AssignButton} from './AssignButton';

const CURRENT_USER = 'demo';
const USER_TASK_KEY = '2251799813685281';
const PERMISSION_ERROR = "You don't have the necessary permissions. Contact your admin to request access.";

const assignmentRequestSchema = assignTaskRequestBodySchema.extend({
	assignee: z.literal(CURRENT_USER),
	allowOverride: z.literal(false),
});

function getWrapper() {
	const queryClient = new QueryClient({
		defaultOptions: {
			queries: {retry: false},
		},
	});

	const Wrapper: React.FC<{children: React.ReactNode}> = ({children}) => (
		<QueryClientProvider client={queryClient}>
			<TooltipProvider>{children}</TooltipProvider>
			<Toaster />
		</QueryClientProvider>
	);

	return Wrapper;
}

describe('<AssignButton />', () => {
	afterEach(async () => {
		await cleanup();
		vi.useRealTimers();
		toast.dismiss();
	});

	it('should render assign action for an unassigned task', async () => {
		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Unassign'})).not.toBeInTheDocument();
	});

	it('should render unassign action for an assigned task', async () => {
		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).not.toBeInTheDocument();
	});

	it('should assign the task to the current user', async ({worker}) => {
		vi.useFakeTimers();

		worker.use(
			mockAssignTaskEndpoint({
				schema: assignmentRequestSchema,
				failureResponse: HttpResponse.json({error: 'bad request'}, {status: 400}),
				successResponse: new HttpResponse(null, {status: 200}),
				delay: 500,
			}),
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: CURRENT_USER, state: 'CREATED'})),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await vi.advanceTimersByTimeAsync(1000);
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeVisible();
	});

	it('should unassign the task', async ({worker}) => {
		vi.useFakeTimers();

		worker.use(
			mockUnassignTaskEndpoint({
				successResponse: new HttpResponse(null, {status: 200}),
				delay: 500,
			}),
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: null, state: 'CREATED'})),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Unassign'}));

		await vi.advanceTimersByTimeAsync(1000);
		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeVisible();
	});

	it('should assign the task when clicked right after an unassignment settles', async ({worker}) => {
		vi.useFakeTimers();

		worker.use(
			mockUnassignTaskEndpoint({
				successResponse: new HttpResponse(null, {status: 200}),
				delay: 500,
			}),
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: null, state: 'CREATED'})),
			}),
			mockAssignTaskEndpoint({
				schema: assignmentRequestSchema,
				failureResponse: HttpResponse.json({error: 'bad request'}, {status: 400}),
				successResponse: new HttpResponse(null, {status: 200}),
				delay: 500,
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Unassign'}));
		await expect.element(screen.getByText('Unassigning...')).toBeVisible();

		await vi.advanceTimersByTimeAsync(500);
		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeEnabled();

		screen.rerender(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
		);
		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await expect.element(screen.getByText('Assigning...')).toBeVisible();
	});

	it('should unassign the task when clicked right after an assignment settles', async ({worker}) => {
		vi.useFakeTimers();

		worker.use(
			mockAssignTaskEndpoint({
				schema: assignmentRequestSchema,
				failureResponse: HttpResponse.json({error: 'bad request'}, {status: 400}),
				successResponse: new HttpResponse(null, {status: 200}),
				delay: 500,
			}),
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: CURRENT_USER, state: 'CREATED'})),
			}),
			mockUnassignTaskEndpoint({
				successResponse: new HttpResponse(null, {status: 200}),
				delay: 500,
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));
		await expect.element(screen.getByText('Assigning...')).toBeVisible();

		await vi.advanceTimersByTimeAsync(500);
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeEnabled();

		screen.rerender(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
		);
		await userEvent.click(screen.getByRole('button', {name: 'Unassign'}));

		await expect.element(screen.getByText('Unassigning...')).toBeVisible();
	});

	it.for([
		{body: 'an empty body', response: new HttpResponse(null, {status: 403})},
		{
			body: 'a problem detail',
			response: HttpResponse.json(
				createProblemDetails({
					title: 'FORBIDDEN',
					status: 403,
					detail: "Unauthorized to perform operation 'UPDATE' on resource 'USER_TASK'",
				}),
				{status: 403},
			),
		},
	])('should show an assignment permission error for a 403 with $body', async ({response}, {worker}) => {
		worker.use(mockAssignTaskEndpoint({successResponse: response}));

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await expect.element(screen.getByText("Couldn't assign the task")).toBeVisible();
		await expect.element(screen.getByText(PERMISSION_ERROR)).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeVisible();
	});

	it('should show an error and not call the backend when the current user has an empty username', async () => {
		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser=""
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await expect.element(screen.getByText("Couldn't assign the task")).toBeVisible();
		await expect
			.element(screen.getByText("You don't have a username. Contact your Tasklist administrator."))
			.toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeVisible();
	});

	it('should show an error and not call the backend when the current user has a null username', async () => {
		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={null}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await expect.element(screen.getByText("Couldn't assign the task")).toBeVisible();
		await expect
			.element(screen.getByText("You don't have a username. Contact your Tasklist administrator."))
			.toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeVisible();
	});

	it('should show an unassignment permission error notification', async ({worker}) => {
		worker.use(
			mockUnassignTaskEndpoint({
				successResponse: HttpResponse.json(
					createProblemDetails({
						title: 'FORBIDDEN',
						status: 403,
						detail: "Unauthorized to perform operation 'UPDATE' on resource 'USER_TASK'",
						instance: `/v2/user-tasks/${USER_TASK_KEY}/assignee`,
					}),
					{status: 403},
				),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Unassign'}));

		await expect.element(screen.getByText("Couldn't unassign the task")).toBeVisible();
		await expect.element(screen.getByText(PERMISSION_ERROR)).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeVisible();
	});

	it('should show the denial reason for an assignment conflict', async ({worker}) => {
		worker.use(
			mockAssignTaskEndpoint({
				successResponse: HttpResponse.json(
					createProblemDetails({
						title: 'CONFLICT',
						status: 409,
						detail: "Command rejected: Reason to deny: 'User not in candidate list'",
					}),
					{status: 409},
				),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await expect.element(screen.getByText("Couldn't assign the task")).toBeVisible();
		await expect.element(screen.getByText('User not in candidate list')).toBeVisible();
	});

	it('should show delayed notification and finish assignment after timeout', async ({worker}) => {
		worker.use(
			mockAssignTaskEndpoint({
				successResponse: HttpResponse.json(
					createProblemDetails({title: 'DEADLINE_EXCEEDED', status: 504, detail: 'Request timed out'}),
					{status: 504},
				),
			}),
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: null, state: 'CREATED'})),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Assign to me'}));

		await expect.element(screen.getByText('Task assignment delayed')).toBeVisible();
		await expect
			.element(
				screen.getByText('The task assignment is taking longer than expected to process. It will complete shortly'),
			)
			.toBeVisible();

		worker.use(
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: null, state: 'CREATED'})),
			}),
		);

		screen.rerender(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
		);

		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeVisible();
	});

	it('should show delayed notification and finish unassignment after timeout', async ({worker}) => {
		worker.use(
			mockUnassignTaskEndpoint({
				successResponse: HttpResponse.json(
					createProblemDetails({
						title: 'DEADLINE_EXCEEDED',
						status: 504,
						detail: 'Request timed out',
						instance: `/v2/user-tasks/${USER_TASK_KEY}/assignee`,
					}),
					{status: 504},
				),
			}),
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: CURRENT_USER, state: 'CREATED'})),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await userEvent.click(screen.getByRole('button', {name: 'Unassign'}));

		await expect.element(screen.getByText('Task unassignment delayed')).toBeVisible();
		await expect
			.element(
				screen.getByText('The task unassignment is taking longer than expected to process. It will complete shortly'),
			)
			.toBeVisible();

		worker.use(
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: CURRENT_USER, state: 'CREATED'})),
			}),
		);

		screen.rerender(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
		);

		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeVisible();
	});

	it('should show assigning state when mounted with an assigning unassigned task', async ({worker}) => {
		worker.use(
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: CURRENT_USER, state: 'ASSIGNING'})),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="ASSIGNING"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await expect.element(screen.getByText('Assigning...')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).not.toBeInTheDocument();

		worker.use(
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: CURRENT_USER, state: 'CREATED'})),
			}),
		);

		screen.rerender(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
		);

		await expect.element(screen.getByRole('button', {name: 'Unassign'})).toBeVisible();
	});

	it('should show unassigning state when mounted with an assigning assigned task', async ({worker}) => {
		worker.use(
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: null, state: 'ASSIGNING'})),
			}),
		);

		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={CURRENT_USER}
				taskState="ASSIGNING"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);

		await expect.element(screen.getByText('Unassigning...')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).not.toBeInTheDocument();

		worker.use(
			mockGetUserTaskEndpoint({
				successResponse: HttpResponse.json(createUserTask({assignee: null, state: 'CREATED'})),
			}),
		);

		screen.rerender(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended={false}
				assignee={null}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
		);

		await expect.element(screen.getByRole('button', {name: 'Assign to me'})).toBeVisible();
	});

	it.for([
		{assignee: null, name: 'Assign to me'},
		{assignee: CURRENT_USER, name: 'Unassign'},
	])('should disable the "$name" action of a suspended task and explain why', async ({assignee, name}) => {
		const screen = await render(
			<AssignButton
				userTaskKey={USER_TASK_KEY}
				isSuspended
				assignee={assignee}
				taskState="CREATED"
				currentUser={CURRENT_USER}
			/>,
			{wrapper: getWrapper()},
		);
		const button = screen.getByRole('button', {name});

		await expect.element(button).toBeDisabled();

		await userEvent.hover(button, {force: true});

		await expect
			.element(
				screen.getByRole('tooltip', {
					name: 'Process instance suspended. Available again when it resumes.',
				}),
			)
			.toBeVisible();
	});
});
