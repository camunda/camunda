/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {HttpResponse} from 'msw';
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
	mockDeleteResourceEndpoint,
	mockQueryBatchOperationsEndpoint,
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
import {
	createBatchOperation,
	createQueryBatchOperationsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {Notifications} from '#/shared/notifications/components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {selectedDefinitionsQuery} from '#/operate/shared/queries/processDefinitions.queries';
import {BatchOperations} from '#/operate/pages/BatchOperations/BatchOperations';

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
const ACTIVE_BATCH = createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state: 'ACTIVE', endDate: null});
const COMPLETED_BATCH = createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY});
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

function mockDefinitionPage(
	page: QueryProcessDefinitionsResponseBody,
	after: z.ZodType = z.undefined().optional(),
	once = false,
) {
	return mockQueryProcessDefinitionsEndpoint({
		schema: z.object({
			filter: selectedDefinitionFilter,
			page: z.object({after}),
		}),
		successResponse: HttpResponse.json(page),
		failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		once,
	});
}

function mockRunningInstancesCount(totalItems: number) {
	return mockQueryProcessInstancesEndpoint({
		schema: z.strictObject({
			filter: z.strictObject({
				processDefinitionKey: z.strictObject({$eq: z.literal(DEFINITION.processDefinitionKey)}),
				$or: z.tuple([
					z.strictObject({
						state: z.strictObject({$in: z.tuple([z.literal('ACTIVE'), z.literal('SUSPENDED')])}),
					}),
					z.strictObject({hasIncident: z.literal(true)}),
				]),
			}),
			page: z.strictObject({from: z.literal(0), limit: z.literal(0)}),
		}),
		successResponse: HttpResponse.json(createQueryProcessInstancesResponse({page: {totalItems}})),
		failureResponse: new HttpResponse(null, {status: 400}),
	});
}

function mockBatchOperation(batch: BatchOperation, once = false) {
	return mockGetBatchOperationEndpoint({successResponse: HttpResponse.json(batch), once});
}

function mockListedBatch(batch: BatchOperation) {
	return mockQueryBatchOperationsEndpoint({
		successResponse: HttpResponse.json(createQueryBatchOperationsResponse({items: [batch]})),
	});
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

	it.for([
		{definition: DEFINITION, action: SUSPEND_ACTION_NAME},
		{definition: SUSPENDED_DEFINITION, action: RESUME_ACTION_NAME},
	])('should still disable $action when revisiting a version being deleted', async ({definition, action}, {worker}) => {
		worker.use(
			mockDefinitionVersions([definition]),
			mockRunningInstancesCount(0),
			mockDeleteResourceEndpoint({successResponse: new HttpResponse(null, {status: 204}), delay: 'infinite'}),
		);
		const screen = await renderOperations(definition);

		await userEvent.click(screen.getByRole('button', {name: DELETE_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Yes, I confirm I want to delete this process definition.'));
		await userEvent.click(dialog.getByRole('button', {name: 'Delete', exact: true}));
		await expect.element(screen.getByRole('button', {name: action})).toBeDisabled();

		const version = screen.getByRole('combobox', {name: 'Version'});
		await userEvent.selectOptions(version, 'all');
		await userEvent.selectOptions(version, '2');
		await expect.element(screen.getByRole('button', {name: action})).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeDisabled();
	});

	it.for([
		{status: 404, current: {...DEFINITION, state: 'DELETED'}, tag: 'Deleted'},
		{status: 409, current: SUSPENDED_DEFINITION, tag: 'Suspended'},
	] as const)(
		'should refresh the version and show the error on HTTP $status',
		async ({status, current, tag}, {worker}) => {
			worker.use(
				mockDefinitionVersions([DEFINITION]),
				mockRunningInstancesCount(0),
				mockSuspendProcessDefinitionsEndpoint({successResponse: new HttpResponse(null, {status})}),
			);
			const screen = await renderWithRouter(SelectedOperationsPage, {path: '/operate/processes'});
			await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
			worker.use(mockDefinitionVersions([current]));
			await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Suspend', exact: true}));

			await expect.element(screen.getByText("Couldn't create operation", {exact: true})).toBeVisible();
			await expect.element(screen.getByText(tag, {exact: true})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).not.toBeInTheDocument();
		},
	);

	it('should keep both actions pending across remounts and report confirmation after leaving the version', async ({
		worker,
	}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({successResponse: suspensionResponse('SUSPENDED')}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Suspend', exact: true}));
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeDisabled();

		const version = screen.getByRole('combobox', {name: 'Version'});
		await userEvent.selectOptions(version, 'all');
		await expect.element(version).toHaveValue('all');
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).not.toBeInTheDocument();
		await userEvent.selectOptions(version, '2');
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeDisabled();
		await userEvent.selectOptions(version, 'all');
		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).not.toBeInTheDocument();

		worker.use(mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}));
		vi.setTimerTickMode('nextTimerAsync');
		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).toBeVisible();

		await userEvent.selectOptions(version, '2');
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeEnabled();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();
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
			mockBatchOperation(COMPLETED_BATCH),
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
		'should enable or disable deletion based on the fresh running instances count once the $action instances batch operation completes',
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
				mockBatchOperation(ACTIVE_BATCH),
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

			worker.use(mockRunningInstancesCount(countAfter), mockBatchOperation(COMPLETED_BATCH));

			const deleteAfterButton = screen.getByRole('button', {name: deleteAfter});
			vi.setTimerTickMode('nextTimerAsync');
			await expect.element(deleteAfterButton).toHaveProperty('disabled', deleteDisabledAfter);
			await expect.element(deleteBeforeButton).not.toBeInTheDocument();
		},
	);

	it.for([
		{state: 'ACTIVE', finalState: 'COMPLETED', finalLabel: 'Completed', unfinishedReads: 62},
		{state: 'COMPLETED', finalState: 'COMPLETED', finalLabel: 'Completed', unfinishedReads: 2},
		{
			state: 'PARTIALLY_COMPLETED',
			finalState: 'PARTIALLY_COMPLETED',
			finalLabel: 'Partially completed',
			unfinishedReads: 2,
		},
		{state: 'FAILED', finalState: 'FAILED', finalLabel: 'Failed', unfinishedReads: 2},
	] as const)(
		'should refresh the batch list after leaving the version when the $state batch finishes processing its items',
		async ({state, finalState, finalLabel, unfinishedReads}, {worker}) => {
			const unfinished = {...ACTIVE_BATCH, state};
			const finished = {...COMPLETED_BATCH, state: finalState};
			const firstBatchRead = new TextEncoderStream();
			worker.use(
				mockDefinitionVersions([SUSPENDED_DEFINITION]),
				mockRunningInstancesCount(0),
				mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY)}),
				mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
				mockGetBatchOperationEndpoint({successResponse: new Response(firstBatchRead.readable), once: true}),
				mockBatchOperation(unfinished),
				mockListedBatch(ACTIVE_BATCH),
			);
			const screen = await renderWithRouter(
				() => (
					<>
						<OperationsPage definition={SUSPENDED_DEFINITION} />
						<BatchOperations page={1} pageSize={20} sort="endDate+DESC" />
					</>
				),
				{path: '/operate/processes'},
			);
			await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();
			await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
			const dialog = screen.getByRole('dialog');
			await userEvent.click(dialog.getByText('Also resume the suspended process instances of this version'));
			await userEvent.click(dialog.getByRole('button', {name: 'Resume', exact: true}));
			await expect.element(screen.getByText('Version 2 resumed', {exact: true})).toBeVisible();
			vi.useFakeTimers({
				toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'],
				shouldClearNativeTimers: true,
			});
			worker.use(mockRunningInstancesCount(1));
			const writer = firstBatchRead.writable.getWriter();
			await writer.write(JSON.stringify(unfinished));
			await writer.close();
			await expect.element(screen.getByRole('button', {name: RUNNING_INSTANCES_TITLE})).toBeDisabled();
			await userEvent.selectOptions(screen.getByRole('combobox', {name: 'Version'}), 'all');
			await expect.element(screen.getByRole('button', {name: RESUME_ACTION_NAME})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('status', {name: 'Batch operation status: Active'})).toBeVisible();

			worker.use(
				...Array.from({length: unfinishedReads}, () => [
					mockGetBatchOperationEndpoint({successResponse: new HttpResponse(null, {status: 503}), once: true}),
					mockBatchOperation(unfinished, true),
				]).flat(),
				mockBatchOperation(finished),
				mockListedBatch(finished),
			);
			vi.setTimerTickMode('nextTimerAsync');
			await expect.element(screen.getByRole('status', {name: `Batch operation status: ${finalLabel}`})).toBeVisible();
			await expect
				.element(screen.getByRole('alertdialog', {name: /confirm batch operation status/}))
				.not.toBeInTheDocument();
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

	it('should stop tracking an unfinished batch at the deadline and link to it after leaving the version', async ({
		worker,
	}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY)}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
			mockBatchOperation(ACTIVE_BATCH),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);
		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also resume the suspended process instances of this version'));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(dialog.getByRole('button', {name: 'Resume', exact: true}));
		await expect.element(screen.getByText('Version 2 resumed', {exact: true})).toBeVisible();
		await userEvent.selectOptions(screen.getByRole('combobox', {name: 'Version'}), 'all');

		await vi.advanceTimersByTimeAsync(60 * 60 * 1000);
		const warning = screen.getByRole('alertdialog', {name: /confirm batch operation status/});
		await userEvent.click(warning.getByRole('button', {name: 'Go to operation details'}));
		expect(screen.router.state.location.pathname).toBe(`/operate/batch-operations/${BATCH_OPERATION_KEY}`);
	});

	it('should not report the old definition or batch after logout', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED', BATCH_OPERATION_KEY)}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
			mockBatchOperation(ACTIVE_BATCH),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);
		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also resume the suspended process instances of this version'));
		worker.use(mockRunningInstancesCount(1));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(dialog.getByRole('button', {name: 'Resume', exact: true}));
		await expect.element(screen.getByRole('button', {name: RUNNING_INSTANCES_TITLE})).toBeDisabled();
		await userEvent.selectOptions(screen.getByRole('combobox', {name: 'Version'}), 'all');

		screen.queryClient.clear();
		worker.use(mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}));
		await vi.advanceTimersByTimeAsync(60 * 60 * 1000);
		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toHaveValue('all');
		await expect.element(screen.getByRole('alertdialog')).not.toBeInTheDocument();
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
			mockBatchOperation(ACTIVE_BATCH),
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

		worker.use(mockRunningInstancesCount(1), mockBatchOperation(COMPLETED_BATCH));
		vi.setTimerTickMode('nextTimerAsync');
		await expect.element(screen.getByRole('button', {name: RUNNING_INSTANCES_TITLE})).toBeDisabled();
	});

	it('should link to the accepted batch when the detail never shows the suspension', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION, VERSION_1]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(true),
				successResponse: suspensionResponse('SUSPENDED', BATCH_OPERATION_KEY),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
			mockBatchOperation(COMPLETED_BATCH),
		);
		const screen = await renderWithRouter(SelectedOperationsPage, {path: '/operate/processes'});

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also suspend the running process instances of this version'));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeDisabled();
		vi.setTimerTickMode('nextTimerAsync');

		const warning = screen.getByRole('alertdialog', {name: 'The change to version 2 is not visible yet'});
		await expect.element(warning.getByRole('button', {name: 'Go to operation details'})).toBeVisible();
		await expect
			.element(warning.getByText('The request was accepted. Refresh the page in a moment to see the updated state.'))
			.toBeVisible();
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeEnabled();
		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).not.toBeInTheDocument();
	});

	it('should warn without batch details when the selected list never shows the resumption', async ({worker}) => {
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
		const screen = await renderWithRouter(SelectedOperationsPage, {path: '/operate/processes'});

		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true}));
		await expect.element(screen.getByRole('button', {name: RESUME_ACTION_NAME})).toBeDisabled();
		vi.setTimerTickMode('nextTimerAsync');

		await expect.element(screen.getByText('The change to version 2 is not visible yet')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: RESUME_ACTION_NAME})).toBeEnabled();
		await expect.element(screen.getByText('Version 2 resumed', {exact: true})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Go to operation details'})).not.toBeInTheDocument();
	});

	it('should name the latest active version from every page of versions', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockDefinitionVersions([]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('RESUMED')}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		worker.use(
			mockDefinitionPage(
				createQueryProcessDefinitionsResponse({
					items: [SUSPENDED_DEFINITION],
					page: {totalItems: 2, endCursor: 'versions-page-2'},
				}),
				z.undefined().optional(),
				true,
			),
			mockDefinitionPage(
				createQueryProcessDefinitionsResponse({items: [VERSION_3], page: {totalItems: 2}}),
				z.literal('versions-page-2'),
			),
		);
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
