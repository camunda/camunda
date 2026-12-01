/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {render} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import {TooltipProvider} from '@camunda/design-system';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import type {ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockDeleteResourceEndpoint,
	mockGetProcessDefinitionEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockResumeProcessDefinitionsEndpoint,
	mockSuspendProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {Notifications} from '#/shared/notifications/components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {ProcessOperations} from './ProcessOperations';

const DEFINITION = createProcessDefinition({
	name: 'Order Process',
	processDefinitionId: 'order-process',
	processDefinitionKey: '2251799813685279',
	version: 2,
});
const DELETED_DEFINITION = {...DEFINITION, state: 'DELETED'} satisfies ProcessDefinition;
const ACTION_NAME = 'Delete Process Definition "Order Process - Version 2"';
const HISTORY_ACTION_NAME = 'Delete Process Definition History "Order Process - Version 2"';
const RUNNING_INSTANCES_TITLE = 'Only process definitions without running instances can be deleted.';
const CONFIRMATION = 'Yes, I confirm I want to delete this process definition.';
const VERSION_1 = {...DEFINITION, processDefinitionKey: '2251799813685111', version: 1} satisfies ProcessDefinition;
const SUSPENDED_DEFINITION = {...DEFINITION, state: 'SUSPENDED'} satisfies ProcessDefinition;
const SUSPEND_ACTION_NAME = 'Suspend Process Definition "Order Process - Version 2"';
const RESUME_ACTION_NAME = 'Resume Process Definition "Order Process - Version 2"';
const HISTORY_CONFIRMATION = 'Yes, I confirm I want to permanently delete this process definition history.';

function mockDrainingDefinitions(items: ProcessDefinition[] = []) {
	return mockQueryProcessDefinitionsEndpoint({
		successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
	});
}

function mockDefinitionVersions(items: ProcessDefinition[]) {
	return mockQueryProcessDefinitionsEndpoint({
		schema: z.object({filter: z.object({processDefinitionId: z.object({$eq: z.literal('order-process')})})}),
		successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
		failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
	});
}

function suspensionRequestSchema(includeProcessInstances: boolean) {
	return z.strictObject({
		processDefinitionKey: z.literal(DEFINITION.processDefinitionKey),
		includeProcessInstances: z.literal(includeProcessInstances),
	});
}

function suspensionResponse(
	outcome: 'SUSPENDED' | 'ALREADY_SUSPENDED' | 'RESUMED',
	batchOperationKey: string | null = null,
) {
	return HttpResponse.json({
		processDefinitions: [{processDefinitionKey: DEFINITION.processDefinitionKey, processDefinitionVersion: 2, outcome}],
		batchOperationKey,
	});
}

function mockRunningInstancesCount(totalItems: number) {
	return mockQueryProcessInstancesEndpoint({
		schema: z.strictObject({
			filter: z.strictObject({
				processDefinitionKey: z.strictObject({$eq: z.literal(DEFINITION.processDefinitionKey)}),
				$or: z.tuple([
					z.strictObject({state: z.strictObject({$eq: z.literal('ACTIVE')})}),
					z.strictObject({hasIncident: z.literal(true)}),
				]),
			}),
			page: z.strictObject({from: z.literal(0), limit: z.literal(0)}),
		}),
		successResponse: HttpResponse.json(createQueryProcessInstancesResponse({page: {totalItems}})),
		failureResponse: new HttpResponse(null, {status: 400}),
	});
}

function renderOperations(definition: ProcessDefinition = DEFINITION) {
	return renderWithRouter(
		() => (
			<>
				<ProcessOperations definition={definition} />
				<Notifications />
			</>
		),
		{path: '/operate-preview/processes', initialEntry: '/operate-preview/processes?process=order-process&version=2'},
	);
}

async function confirmDeletion(
	screen: Awaited<ReturnType<typeof renderOperations>>,
	actionName = ACTION_NAME,
	confirmation = CONFIRMATION,
) {
	await userEvent.click(screen.getByRole('button', {name: actionName}));
	await userEvent.click(screen.getByText(confirmation));
	await userEvent.click(screen.getByRole('button', {name: 'Delete', exact: true}));
}

describe('<ProcessOperations /> (design system)', () => {
	afterEach(() => notificationsStore.reset());

	it('should offer deletion of a definition without running instances', async ({worker}) => {
		worker.use(mockDrainingDefinitions(), mockRunningInstancesCount(0));

		const screen = await renderOperations();

		await expect.element(screen.getByRole('button', {name: ACTION_NAME})).toBeEnabled();
		await expect.element(screen.getByText('Deleted', {exact: true})).not.toBeInTheDocument();
	});

	it('should disable deletion while the definition has running instances', async ({worker}) => {
		worker.use(mockDrainingDefinitions(), mockRunningInstancesCount(3));

		const screen = await renderOperations();

		await expect.element(screen.getByRole('button', {name: `Delete. ${RUNNING_INSTANCES_TITLE}`})).toBeDisabled();
	});

	it('should keep deletion enabled while running instances are unknown', async ({worker}) => {
		worker.use(
			mockDrainingDefinitions(),
			mockQueryProcessInstancesEndpoint({successResponse: new HttpResponse(null, {status: 500})}),
		);

		const screen = await renderOperations();

		await expect.element(screen.getByRole('button', {name: ACTION_NAME})).toBeEnabled();
	});

	it.for([
		{source: 'the draining lookup', definition: DEFINITION, drainingDefinitions: [{...DEFINITION, state: 'DRAINING'}]},
		{source: 'the definition state', definition: {...DEFINITION, state: 'DRAINING'}, drainingDefinitions: []},
	] as const)(
		'should replace deletion with the draining tag when $source reports draining',
		async ({definition, drainingDefinitions}, {worker}) => {
			worker.use(mockDrainingDefinitions([...drainingDefinitions]), mockRunningInstancesCount(0));

			const screen = await renderOperations(definition);

			await expect.element(screen.getByText('Draining', {exact: true})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: ACTION_NAME})).not.toBeInTheDocument();
		},
	);

	it('should offer history deletion for a deleted definition still listed as draining', async ({worker}) => {
		worker.use(mockDrainingDefinitions([{...DEFINITION, state: 'DRAINING'}]), mockRunningInstancesCount(0));

		const screen = await renderWithRouter(
			() => (
				<>
					<section aria-label="Listed definition">
						<ProcessOperations definition={DEFINITION} />
					</section>
					<section aria-label="Deleted definition">
						<ProcessOperations definition={DELETED_DEFINITION} />
					</section>
				</>
			),
			{path: '/operate-preview/processes'},
		);

		await expect
			.element(screen.getByRole('region', {name: 'Listed definition'}).getByText('Draining', {exact: true}))
			.toBeVisible();
		const deleted = screen.getByRole('region', {name: 'Deleted definition'});
		await expect.element(deleted.getByRole('button', {name: HISTORY_ACTION_NAME})).toBeEnabled();
		await expect.element(deleted.getByText('Draining', {exact: true})).not.toBeInTheDocument();
	});

	it('should explain the deletion impact and require fresh confirmation after cancel', async ({worker}) => {
		worker.use(mockDrainingDefinitions(), mockRunningInstancesCount(0));
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: ACTION_NAME}));

		const dialog = screen.getByRole('dialog');
		await expect.element(dialog.getByRole('heading', {name: 'Delete Process Definition', exact: true})).toBeVisible();
		await expect.element(dialog.getByText('You are about to delete the following process definition:')).toBeVisible();
		await expect.element(dialog.getByRole('cell', {name: 'Order Process - Version 2'})).toBeVisible();
		await expect
			.element(
				dialog.getByText('Deleting a process definition will permanently remove it and will impact the following:'),
			)
			.toBeVisible();
		await expect
			.element(
				dialog.getByRole('link', {
					name: 'For a detailed overview, please view our guide on deleting a process definition',
				}),
			)
			.toHaveAttribute('href', 'https://docs.camunda.io/docs/components/operate/userguide/delete-resources/');
		await expect.element(dialog.getByRole('button', {name: 'Delete', exact: true})).toBeDisabled();

		await userEvent.click(dialog.getByText(CONFIRMATION));
		await expect.element(dialog.getByRole('button', {name: 'Delete', exact: true})).toBeEnabled();
		await userEvent.click(dialog.getByRole('button', {name: 'Cancel', exact: true}));
		await userEvent.click(screen.getByRole('button', {name: ACTION_NAME}));

		await expect.element(screen.getByRole('checkbox', {name: CONFIRMATION})).not.toBeChecked();
	});

	it.for([
		{change: 'becomes deleted', nextDefinition: DELETED_DEFINITION, confirmation: HISTORY_CONFIRMATION},
		{
			change: 'is replaced by another version',
			nextDefinition: {...DEFINITION, processDefinitionKey: '2251799813685299', version: 3},
			confirmation: CONFIRMATION,
		},
	])(
		'should require a new confirmation when the definition $change while confirming',
		async ({nextDefinition, confirmation}, {worker}) => {
			worker.use(mockDrainingDefinitions(), mockRunningInstancesCount(0));
			const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});
			const renderTree = (definition: ProcessDefinition) => (
				<TooltipProvider>
					<QueryClientProvider client={queryClient}>
						<ProcessOperations definition={definition} />
					</QueryClientProvider>
				</TooltipProvider>
			);
			const screen = await render(renderTree(DEFINITION));

			await userEvent.click(screen.getByRole('button', {name: ACTION_NAME}));
			await userEvent.click(screen.getByText(CONFIRMATION));
			await expect.element(screen.getByRole('button', {name: 'Delete', exact: true})).toBeEnabled();
			await screen.rerender(renderTree(nextDefinition));

			const dialog = screen.getByRole('dialog');
			await expect.element(dialog.getByRole('checkbox', {name: confirmation})).not.toBeChecked();
			await expect.element(dialog.getByRole('button', {name: 'Delete', exact: true})).toBeDisabled();
		},
	);

	it('should mark a deleted definition and offer permanent history deletion', async ({worker}) => {
		worker.use(mockDrainingDefinitions(), mockRunningInstancesCount(0));
		const screen = await renderOperations(DELETED_DEFINITION);

		await expect.element(screen.getByText('Deleted', {exact: true})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: HISTORY_ACTION_NAME}));

		const dialog = screen.getByRole('dialog');
		await expect
			.element(
				dialog.getByText(
					'This process definition is already deleted. Continuing will permanently remove its remaining history:',
				),
			)
			.toBeVisible();
		await expect
			.element(
				dialog.getByText(
					'Deleting the remaining process definition history is permanent and will impact the following:',
				),
			)
			.toBeVisible();
		await expect.element(dialog.getByRole('checkbox', {name: HISTORY_CONFIRMATION})).not.toBeChecked();
	});

	it.for([
		{name: 'definition', definition: DEFINITION, actionName: ACTION_NAME, confirmation: CONFIRMATION},
		{
			name: 'history',
			definition: DELETED_DEFINITION,
			actionName: HISTORY_ACTION_NAME,
			confirmation: HISTORY_CONFIRMATION,
		},
	])('should disable $name deletion while pending', async ({definition, actionName, confirmation}, {worker}) => {
		worker.use(
			mockDrainingDefinitions(),
			mockRunningInstancesCount(0),
			mockDeleteResourceEndpoint({
				successResponse: HttpResponse.json({resourceKey: DEFINITION.processDefinitionKey, batchOperation: null}),
				delay: 'infinite',
			}),
		);
		const screen = await renderOperations(definition);

		await confirmDeletion(screen, actionName, confirmation);

		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: actionName})).toBeDisabled();
	});

	it.for([
		{name: 'definition', definition: DEFINITION, actionName: ACTION_NAME, confirmation: CONFIRMATION},
		{
			name: 'history',
			definition: DELETED_DEFINITION,
			actionName: HISTORY_ACTION_NAME,
			confirmation: HISTORY_CONFIRMATION,
		},
	])('should notify once $name deletion is created', async ({definition, actionName, confirmation}, {worker}) => {
		worker.use(
			mockDrainingDefinitions(),
			mockRunningInstancesCount(0),
			mockDeleteResourceEndpoint({
				schema: z.strictObject({deleteHistory: z.literal(true)}),
				successResponse: HttpResponse.json({resourceKey: DEFINITION.processDefinitionKey, batchOperation: null}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		const screen = await renderOperations(definition);

		await confirmDeletion(screen, actionName, confirmation);

		await expect.element(screen.getByText('Operation created', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: actionName})).toBeEnabled();
	});

	it.for([
		{
			name: 'a forbidden response',
			response: new HttpResponse(null, {status: 403}),
			title: "You don't have permission to perform this operation",
		},
		{
			name: 'a server error',
			response: new HttpResponse(null, {status: 500}),
			title: "Couldn't create operation",
		},
	])('should notify about $name and allow another attempt', async ({response, title}, {worker}) => {
		worker.use(
			mockDrainingDefinitions(),
			mockRunningInstancesCount(0),
			mockDeleteResourceEndpoint({successResponse: response}),
		);
		const screen = await renderOperations();

		await confirmDeletion(screen);

		await expect.element(screen.getByText(title, {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Operation created', {exact: true})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: ACTION_NAME})).toBeEnabled();

		worker.use(
			mockDeleteResourceEndpoint({
				successResponse: HttpResponse.json({resourceKey: DEFINITION.processDefinitionKey, batchOperation: null}),
			}),
		);
		await confirmDeletion(screen);

		await expect.element(screen.getByText('Operation created', {exact: true})).toBeVisible();
	});

	it('should tell the user how to get access after a forbidden response', async ({worker}) => {
		worker.use(
			mockDrainingDefinitions(),
			mockRunningInstancesCount(0),
			mockDeleteResourceEndpoint({successResponse: new HttpResponse(null, {status: 403})}),
		);
		const screen = await renderOperations();

		await confirmDeletion(screen);

		await expect
			.element(screen.getByText('Contact the administrator if you need access.', {exact: true}))
			.toBeVisible();
	});

	it.for([
		{outcome: 'SUSPENDED', title: 'Version 2 suspended'},
		{outcome: 'ALREADY_SUSPENDED', title: 'Version 2 was already suspended'},
	] as const)(
		'should report a $outcome outcome once the version shows as suspended',
		async ({outcome, title}, {worker}) => {
			worker.use(
				mockDefinitionVersions([DEFINITION, VERSION_1]),
				mockRunningInstancesCount(0),
				mockSuspendProcessDefinitionsEndpoint({
					schema: suspensionRequestSchema(false),
					successResponse: suspensionResponse(outcome),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
				mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
			);
			const screen = await renderOperations();

			await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
			const dialog = screen.getByRole('dialog');
			await expect
				.element(
					dialog.getByText(
						'No new process instances can be started from "Order Process - Version 2" while it is suspended.',
					),
				)
				.toBeVisible();
			await expect
				.element(dialog.getByRole('checkbox', {name: 'Also suspend the running process instances of this version'}))
				.not.toBeChecked();
			await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));

			await expect.element(screen.getByText(title, {exact: true})).toBeVisible();
			await expect.element(screen.getByText('Version 1 is now the latest active version', {exact: true})).toBeVisible();
		},
	);

	it('should confirm the suspension only once the version shows as suspended', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({successResponse: suspensionResponse('SUSPENDED')}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeDisabled();
		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).not.toBeInTheDocument();

		worker.use(mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}));

		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeEnabled();
	});

	it('should mark a suspended version and resume it', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION, VERSION_1]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(false),
				successResponse: suspensionResponse('RESUMED'),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await expect.element(screen.getByText('Suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).not.toBeInTheDocument();
		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true}));

		await expect.element(screen.getByText('Version 2 resumed', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Version 2 is now the latest active version', {exact: true})).toBeVisible();
	});

	it('should also suspend the running instances when the user opts in', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(true),
				successResponse: suspensionResponse('SUSPENDED', '2251799813685999'),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
		);
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also suspend the running process instances of this version'));
		await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('No version of this process is active', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Go to operation details'})).toBeVisible();
	});
});
