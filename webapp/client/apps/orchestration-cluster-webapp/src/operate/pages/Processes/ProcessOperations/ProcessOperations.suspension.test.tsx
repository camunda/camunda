/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect, onTestFinished, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {HttpResponse, type RequestHandler} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {useState} from 'react';
import {useSuspenseQuery} from '@tanstack/react-query';
import {z} from 'zod';
import {
	type BatchOperation,
	type ProcessDefinition,
	type QueryProcessDefinitionsResponseBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetBatchOperationEndpoint,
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
import {createBatchOperation} from '#/shared-test-modules/api-mocks/batch-operations';
import {Notifications} from '#/shared/notifications/components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {selectedDefinitionsQuery} from '#/operate/shared/queries/processDefinitions.queries';

storeSessionState('enabledFeatureFlags', ['processDefinitionSuspension']);
const {ProcessOperations} = await import('./ProcessOperations');
clearSessionState('enabledFeatureFlags');

const DEFINITION = createProcessDefinition({
	name: 'Order Process',
	processDefinitionId: 'order-process',
	processDefinitionKey: '2251799813685279',
	version: 2,
});
const VERSION_1 = {...DEFINITION, processDefinitionKey: '2251799813685111', version: 1} satisfies ProcessDefinition;
const VERSION_3 = {...DEFINITION, processDefinitionKey: '2251799813685333', version: 3} satisfies ProcessDefinition;
const SUSPENDED_DEFINITION = {...DEFINITION, state: 'SUSPENDED'} satisfies ProcessDefinition;
const SUSPEND_ACTION_NAME = 'Suspend Process Definition "Order Process - Version 2"';
const RESUME_ACTION_NAME = 'Resume Process Definition "Order Process - Version 2"';
const DELETE_ACTION_NAME = 'Delete Process Definition "Order Process - Version 2"';
const RUNNING_INSTANCES_TITLE = 'Only process definitions without running instances can be deleted.';
const BATCH_OPERATION_KEY = '2251799813685999';
const selectedDefinitionFilter = z.object({
	processDefinitionId: z.object({$eq: z.literal(DEFINITION.processDefinitionId)}),
	tenantId: z.literal(DEFINITION.tenantId),
});

function mockDefinitionVersions(items: ProcessDefinition[]) {
	return mockQueryProcessDefinitionsEndpoint({
		schema: z.object({filter: selectedDefinitionFilter}),
		successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
		failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
	});
}

function mockDefinitionPage(page: QueryProcessDefinitionsResponseBody, after?: string) {
	return mockQueryProcessDefinitionsEndpoint({
		schema: z.object({
			filter: selectedDefinitionFilter,
			page: z.object({after: after === undefined ? z.undefined().optional() : z.literal(after)}),
		}),
		successResponse: HttpResponse.json(page),
		failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
	});
}

function whenMatched(worker: SetupWorker, expected: RequestHandler, next: () => void) {
	const listener = ({handler}: {handler: RequestHandler}) => {
		if (handler === expected) {
			worker.events.removeListener('request:match', listener);
			next();
		}
	};
	worker.events.on('request:match', listener);
	onTestFinished(() => worker.events.removeListener('request:match', listener));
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

function mockBatchOperation(state: 'ACTIVE' | 'COMPLETED') {
	return mockGetBatchOperationEndpoint({
		successResponse: HttpResponse.json(
			createBatchOperation({
				batchOperationKey: BATCH_OPERATION_KEY,
				state,
				...(state === 'ACTIVE' ? {endDate: null} : {}),
			}),
		),
	});
}

function finishBatchWithRunningInstance(worker: SetupWorker, state: BatchOperation['state'] = 'COMPLETED') {
	const finished = mockGetBatchOperationEndpoint({
		successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state})),
	});
	whenMatched(worker, finished, () => worker.use(mockRunningInstancesCount(1)));
	return finished;
}

function suspensionRequestSchema(includeProcessInstances: boolean) {
	return z.strictObject({
		processDefinitionKey: z.literal(DEFINITION.processDefinitionKey),
		includeProcessInstances: z.literal(includeProcessInstances),
	});
}

function suspensionResponse(
	outcome: 'SUSPENDED' | 'ALREADY_SUSPENDED' | 'RESUMED' | 'ALREADY_RESUMED',
	batchOperationKey: string | null = null,
) {
	return HttpResponse.json({
		processDefinitions: [{processDefinitionKey: DEFINITION.processDefinitionKey, processDefinitionVersion: 2, outcome}],
		batchOperationKey,
	});
}

const OperationsPage: React.FC<{definition: ProcessDefinition}> = ({definition}) => {
	const version = String(definition.version);
	const [selectedVersion, setSelectedVersion] = useState(version);
	return (
		<>
			<label>
				Version
				<select value={selectedVersion} onChange={(event) => setSelectedVersion(event.target.value)}>
					<option value="all">All versions</option>
					<option value={version}>{version}</option>
				</select>
			</label>
			{selectedVersion === version && <ProcessOperations definition={definition} />}
			<Notifications />
		</>
	);
};

function renderOperations(definition: ProcessDefinition = DEFINITION) {
	return renderWithRouter(() => <OperationsPage definition={definition} />, {
		path: '/operate/processes',
		initialEntry: '/operate/processes?process=order-process&version=2',
	});
}

function SelectedOperationsPage() {
	const {data} = useSuspenseQuery(
		selectedDefinitionsQuery(DEFINITION.processDefinitionId, DEFINITION.tenantId, {
			retry: false,
			requireComplete: true,
			selectionVersion: DEFINITION.version,
		}),
	);
	const selected = data.find(({processDefinitionKey}) => processDefinitionKey === DEFINITION.processDefinitionKey);
	return selected && <OperationsPage definition={selected} />;
}

describe('<ProcessOperations /> definition suspension', () => {
	afterEach(() => {
		vi.useRealTimers();
		notificationsStore.reset();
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
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION), once: true}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
		);
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeDisabled();
		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).not.toBeInTheDocument();

		vi.setTimerTickMode('nextTimerAsync');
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

	it('should report a version that was already active', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('ALREADY_RESUMED')}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true}));

		await expect.element(screen.getByText('Version 2 was already active', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Version 2 is now the latest active version', {exact: true})).toBeVisible();
	});

	it.for([
		{status: 403, title: "You don't have permission to perform this operation"},
		{status: 409, title: "Couldn't create operation"},
		{status: 500, title: "Couldn't create operation"},
	] as const)(
		'should report a suspension rejected with status $status and allow another attempt',
		async ({status, title}, {worker}) => {
			worker.use(
				mockDefinitionVersions([DEFINITION]),
				mockRunningInstancesCount(0),
				mockSuspendProcessDefinitionsEndpoint({successResponse: new HttpResponse(null, {status})}),
			);
			const screen = await renderOperations();

			await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
			await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Suspend', exact: true}));

			await expect.element(screen.getByText(title, {exact: true})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeEnabled();
			await expect.element(screen.getByText('Version 2 suspended', {exact: true})).not.toBeInTheDocument();
		},
	);

	it('should stop waiting without reporting once the user leaves the selected version', async ({worker}) => {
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

		const version = screen.getByRole('combobox', {name: 'Version'});
		await userEvent.selectOptions(version, 'all');
		await expect.element(version).toHaveValue('all');
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).not.toBeInTheDocument();
		await userEvent.selectOptions(version, '2');

		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeEnabled();
		await expect
			.element(screen.getByText(/Version 2 suspended|The change to version 2 is not visible yet/))
			.not.toBeInTheDocument();
	});

	it('should return focus to the action once the confirmation closes', async ({worker}) => {
		worker.use(mockDefinitionVersions([DEFINITION]), mockRunningInstancesCount(0));
		const screen = await renderOperations();
		const suspendAction = screen.getByRole('button', {name: SUSPEND_ACTION_NAME});

		await userEvent.click(suspendAction);
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Cancel'}));

		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
		await expect.element(suspendAction).toHaveFocus();

		await userEvent.click(suspendAction);
		await expect.element(screen.getByRole('dialog')).toBeVisible();
		await userEvent.keyboard('{Escape}');

		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
		await expect.element(suspendAction).toHaveFocus();
	});

	it('should also suspend the running instances when the user opts in', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(true),
				successResponse: suspensionResponse('SUSPENDED', BATCH_OPERATION_KEY),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
			mockBatchOperation('COMPLETED'),
		);
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also suspend the running process instances of this version'));
		await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('No version of this process is active', {exact: true})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Go to operation details'}));
		expect(screen.router.state.location.pathname).toBe(`/operate/batch-operations/${BATCH_OPERATION_KEY}`);
	});

	it.for([
		{
			action: 'Resume',
			actionName: RESUME_ACTION_NAME,
			countBefore: 0,
			countAfter: 1,
			deleteDisabledAfter: true,
			currentDefinition: SUSPENDED_DEFINITION,
			resultingDefinition: DEFINITION,
			outcome: 'RESUMED',
			includeInstances: 'Also resume the suspended process instances of this version',
			deleteBefore: DELETE_ACTION_NAME,
			deleteAfter: RUNNING_INSTANCES_TITLE,
		},
		{
			action: 'Suspend',
			actionName: SUSPEND_ACTION_NAME,
			countBefore: 1,
			countAfter: 0,
			deleteDisabledAfter: false,
			currentDefinition: DEFINITION,
			resultingDefinition: SUSPENDED_DEFINITION,
			outcome: 'SUSPENDED',
			includeInstances: 'Also suspend the running process instances of this version',
			deleteBefore: RUNNING_INSTANCES_TITLE,
			deleteAfter: DELETE_ACTION_NAME,
		},
	] as const)(
		'should refresh whether the version can be deleted once the $action instances batch operation completes',
		async (
			{
				action,
				actionName,
				countBefore,
				countAfter,
				deleteDisabledAfter,
				currentDefinition,
				resultingDefinition,
				outcome,
				includeInstances,
				deleteBefore,
				deleteAfter,
			},
			{worker},
		) => {
			worker.use(
				mockDefinitionVersions([currentDefinition]),
				mockRunningInstancesCount(countBefore),
				mockSuspendProcessDefinitionsEndpoint({
					schema: suspensionRequestSchema(true),
					successResponse: suspensionResponse('SUSPENDED', BATCH_OPERATION_KEY),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
				mockResumeProcessDefinitionsEndpoint({
					schema: suspensionRequestSchema(true),
					successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
				mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(resultingDefinition)}),
				mockBatchOperation('ACTIVE'),
			);
			const screen = await renderOperations(currentDefinition);
			const deleteBeforeButton = screen.getByRole('button', {name: deleteBefore});
			await expect.element(deleteBeforeButton).toBeVisible();

			await userEvent.click(screen.getByRole('button', {name: actionName}));
			const dialog = screen.getByRole('dialog');
			await userEvent.click(dialog.getByText(includeInstances));
			vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
			await userEvent.click(dialog.getByRole('button', {name: action, exact: true}));

			await expect.element(screen.getByText(`Version 2 ${outcome.toLowerCase()}`, {exact: true})).toBeVisible();
			await vi.advanceTimersByTimeAsync(5000);
			await expect.element(deleteBeforeButton).toBeVisible();

			worker.use(mockRunningInstancesCount(countAfter), mockBatchOperation('COMPLETED'));

			const deleteAfterButton = screen.getByRole('button', {name: deleteAfter});
			vi.setTimerTickMode('nextTimerAsync');
			await expect.element(deleteAfterButton).toHaveProperty('disabled', deleteDisabledAfter);
			await expect.element(deleteBeforeButton).not.toBeInTheDocument();
		},
	);

	it.for([
		{state: 'ACTIVE', finalState: 'COMPLETED', unfinishedReads: 62},
		{state: 'COMPLETED', finalState: 'COMPLETED', unfinishedReads: 2},
		{state: 'PARTIALLY_COMPLETED', finalState: 'PARTIALLY_COMPLETED', unfinishedReads: 2},
		{state: 'FAILED', finalState: 'FAILED', unfinishedReads: 2},
	] as const)(
		'should refresh Delete eligibility after the last item is processed when the batch reports $state',
		async ({state, finalState, unfinishedReads}, {worker}) => {
			worker.use(
				mockDefinitionVersions([SUSPENDED_DEFINITION]),
				mockRunningInstancesCount(0),
				mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY)}),
				mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
				...Array.from({length: unfinishedReads}, () => [
					mockGetBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 503}), once: true}),
					mockGetBatchOperationEndpoint({
						successResponse: HttpResponse.json(
							createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state, endDate: null}),
						),
						once: true,
					}),
				]).flat(),
				finishBatchWithRunningInstance(worker, finalState),
			);
			const screen = await renderOperations(SUSPENDED_DEFINITION);
			await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();
			await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
			const dialog = screen.getByRole('dialog');
			await userEvent.click(dialog.getByText('Also resume the suspended process instances of this version'));
			vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
			await userEvent.click(dialog.getByRole('button', {name: 'Resume', exact: true}));
			vi.setTimerTickMode('nextTimerAsync');
			await expect.element(screen.getByRole('button', {name: RUNNING_INSTANCES_TITLE})).toBeDisabled();
		},
	);

	it('should warn with a link to the accepted batch when its status cannot be read', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY)}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
			mockGetBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 503})}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);
		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also resume the suspended process instances of this version'));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
		await userEvent.click(dialog.getByRole('button', {name: 'Resume', exact: true}));
		vi.setTimerTickMode('nextTimerAsync');

		const warning = screen.getByRole('alertdialog', {name: /confirm batch operation status/});
		await expect.element(warning.getByRole('button', {name: 'Go to operation details'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: RESUME_ACTION_NAME})).toBeEnabled();
	});

	it('should keep Delete eligibility up to date after revisiting a definition with an unfinished batch', async ({
		worker,
	}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY)}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
			mockBatchOperation('ACTIVE'),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);
		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also resume the suspended process instances of this version'));
		await userEvent.click(dialog.getByRole('button', {name: 'Resume', exact: true}));
		await userEvent.click(
			screen.getByRole('alertdialog', {name: 'Version 2 resumed'}).getByRole('button', {name: 'close notification'}),
		);
		const version = screen.getByRole('combobox', {name: 'Version'});
		await userEvent.selectOptions(version, 'all');
		await expect.element(version).toHaveValue('all');
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).not.toBeInTheDocument();
		await userEvent.selectOptions(version, '2');
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();

		worker.use(finishBatchWithRunningInstance(worker));
		vi.setTimerTickMode('nextTimerAsync');
		await expect.element(screen.getByRole('button', {name: RUNNING_INSTANCES_TITLE})).toBeDisabled();
	});

	it.for([
		{
			action: 'Suspend',
			actionName: SUSPEND_ACTION_NAME,
			selectedOptions: ['Also suspend the running process instances of this version'],
			currentDefinition: DEFINITION,
			laggingRead: 'detail GET',
			outcome: 'SUSPENDED',
			detailsActions: 1,
		},
		{
			action: 'Resume',
			actionName: RESUME_ACTION_NAME,
			selectedOptions: [],
			currentDefinition: SUSPENDED_DEFINITION,
			laggingRead: 'selected search',
			outcome: 'RESUMED',
			detailsActions: 0,
		},
	] as const)(
		'should warn and allow another $action when the $laggingRead never shows the new state',
		async ({action, actionName, selectedOptions, currentDefinition, outcome, detailsActions}, {worker}) => {
			worker.use(
				mockDefinitionVersions([currentDefinition, VERSION_1]),
				mockRunningInstancesCount(0),
				mockSuspendProcessDefinitionsEndpoint({
					schema: suspensionRequestSchema(true),
					successResponse: suspensionResponse('SUSPENDED', BATCH_OPERATION_KEY),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
				mockResumeProcessDefinitionsEndpoint({
					schema: suspensionRequestSchema(false),
					successResponse: suspensionResponse('RESUMED'),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
				mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
				mockBatchOperation('COMPLETED'),
			);
			const screen = await renderWithRouter(SelectedOperationsPage, {path: '/operate/processes'});

			await userEvent.click(screen.getByRole('button', {name: actionName}));
			const dialog = screen.getByRole('dialog');
			for (const option of selectedOptions) {
				await userEvent.click(dialog.getByText(option));
			}
			vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
			await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: action, exact: true}));
			await expect.element(screen.getByRole('button', {name: actionName})).toBeDisabled();
			vi.setTimerTickMode('nextTimerAsync');
			await expect.element(screen.getByText('The change to version 2 is not visible yet')).toBeVisible();

			await expect
				.element(
					screen.getByText('The request was accepted. Refresh the page in a moment to see the updated state.', {
						exact: true,
					}),
				)
				.toBeVisible();
			await expect.element(screen.getByRole('button', {name: actionName})).toBeEnabled();
			await expect
				.element(screen.getByText(`Version 2 ${outcome.toLowerCase()}`, {exact: true}))
				.not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'Go to operation details'})).toHaveLength(detailsActions);
		},
	);

	it('should name the latest active version from every page of versions', async ({worker}) => {
		const definitionRead = mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)});
		const firstPage = mockDefinitionPage(
			createQueryProcessDefinitionsResponse({
				items: [SUSPENDED_DEFINITION],
				page: {totalItems: 2, endCursor: 'versions-page-2'},
			}),
		);
		const secondPage = mockDefinitionPage(
			createQueryProcessDefinitionsResponse({items: [VERSION_3], page: {totalItems: 2}}),
			'versions-page-2',
		);
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		whenMatched(worker, definitionRead, () => worker.use(firstPage));
		whenMatched(worker, firstPage, () => worker.use(secondPage));
		worker.use(
			mockDefinitionVersions([]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED')}),
			definitionRead,
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true}));

		await expect.element(screen.getByText('Version 2 resumed', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Version 3 is now the latest active version', {exact: true})).toBeVisible();
	});

	it('should not name a latest active version when not every version can be loaded', async ({worker}) => {
		const incompletePage = createQueryProcessDefinitionsResponse({
			items: [SUSPENDED_DEFINITION],
			page: {totalItems: 10000, hasMoreTotalItems: true},
		});
		worker.use(
			mockDefinitionPage(incompletePage),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED')}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true}));

		await expect.element(screen.getByText('Version 2 resumed', {exact: true})).toBeVisible();
		await expect
			.element(screen.getByText(/latest active version|No version of this process is active/))
			.not.toBeInTheDocument();
	});
});
