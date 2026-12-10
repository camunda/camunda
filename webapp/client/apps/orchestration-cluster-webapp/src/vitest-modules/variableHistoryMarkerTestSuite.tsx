/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse, http} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {z} from 'zod';
import {useRouterState} from '@tanstack/react-router';
import {endpoints, type ProcessInstance, type VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryVariableHistoryEndpoint,
	mockGetVariableEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createElementInstance} from '#/shared-test-modules/api-mocks/element-instances';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createQueryVariablesByUserTaskResponse, createVariable} from '#/shared-test-modules/api-mocks/variables';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {ProcessInstancePageProvider} from '#/operate/pages/ProcessInstance/ProcessInstancePageProvider';
import {processInstanceSearchSchema} from '#/operate/pages/ProcessInstance/processInstanceSearch';
import {initialModificationState} from '#/operate/pages/ProcessInstance/modifications/modificationReducer';

const PROCESS_INSTANCE_ID = '2251799813685280';
const VARIABLE_KEY = '9001';
type VariablesPath =
	'/operate/processes/$processInstanceId/variables' | '/operate-preview/processes/$processInstanceId/variables';
type VariablesEntryBase = '/operate/processes' | '/operate-preview/processes';

const ascendingSortSchema = z.object({sort: z.tuple([z.object({order: z.literal('ASC')})])});
const oldestUnfilteredSchema = z.object({
	filter: z.object({variableKey: z.literal(VARIABLE_KEY)}).strict(),
	sort: z.tuple([z.object({order: z.literal('ASC')})]),
	page: z.object({limit: z.literal(1)}).strict(),
});
const descendingFilterByElementIdSchema = z.object({
	filter: z.object({variableKey: z.literal(VARIABLE_KEY), elementId: z.literal('task-1')}).strict(),
	sort: z.tuple([z.object({order: z.literal('DESC')})]),
});
const ascendingFilterByElementIdSchema = z.object({
	filter: z.object({variableKey: z.literal(VARIABLE_KEY), elementId: z.literal('task-1')}).strict(),
	sort: z.tuple([z.object({order: z.literal('ASC')})]),
});
const descendingFilterByElementInstanceSchema = z.object({
	filter: z.object({variableKey: z.literal(VARIABLE_KEY), elementInstanceKey: z.literal('3001')}).strict(),
	sort: z.tuple([z.object({order: z.literal('DESC')})]),
});
const ascendingFilterByElementInstanceSchema = z.object({
	filter: z.object({variableKey: z.literal(VARIABLE_KEY), elementInstanceKey: z.literal('3001')}).strict(),
	sort: z.tuple([z.object({order: z.literal('ASC')})]),
});

afterEach(async () => {
	await cleanup();
	vi.useRealTimers();
});

function createHistoryItem(overrides: Partial<VariableHistoryItem>): VariableHistoryItem {
	return {
		variableHistoryItemKey: '1',
		variableKey: VARIABLE_KEY,
		name: 'order',
		scopeKey: PROCESS_INSTANCE_ID,
		elementInstanceKey: null,
		elementId: null,
		processInstanceKey: PROCESS_INSTANCE_ID,
		rootProcessInstanceKey: null,
		processDefinitionKey: '2251799813685279',
		processDefinitionId: 'my_simple_process',
		tenantId: '<default>',
		timestamp: '2026-01-01T10:00:00.000Z',
		operationType: 'UPDATE',
		variableOperationType: 'API',
		actorType: 'USER',
		actorId: 'demo',
		agentElementId: null,
		value: '"value"',
		isTruncated: false,
		...overrides,
	};
}

const created = createHistoryItem({
	variableHistoryItemKey: '1',
	operationType: 'CREATE',
	variableOperationType: 'PROCESS_INSTANCE_CREATION',
	actorType: 'CLIENT',
	actorId: 'shop-app',
	value: '{"status":"new"}',
});
const updated = createHistoryItem({
	variableHistoryItemKey: '2',
	elementId: 'task-1',
	elementInstanceKey: '3001',
	variableOperationType: 'JOB_COMPLETION',
	actorType: 'CLIENT',
	actorId: 'ai-client',
	agentElementId: 'task-1',
	value: '{"status":"paid"}',
});
const reviewed = createHistoryItem({
	variableHistoryItemKey: '3',
	actorType: 'USER',
	actorId: 'demo',
	variableOperationType: 'API',
	value: '{"status":"reviewed"}',
});
const newerFilteredUpdate = createHistoryItem({
	variableHistoryItemKey: '5',
	elementId: 'task-1',
	elementInstanceKey: '3001',
	variableOperationType: 'API',
	actorType: 'USER',
	actorId: 'reviewer',
	timestamp: '2026-01-01T11:00:00.000Z',
	value: '"newer-filtered-change"',
});
const olderFilteredUpdate = createHistoryItem({
	variableHistoryItemKey: '4',
	elementId: 'task-1',
	elementInstanceKey: '3001',
	variableOperationType: 'API',
	actorType: 'USER',
	actorId: 'reviewer',
	timestamp: '2026-01-01T09:00:00.000Z',
	value: '"older-filtered-change"',
});

function historyResponse(items: VariableHistoryItem[]) {
	return HttpResponse.json(
		createPaginatedResponse({
			items,
			page: {
				totalItems: items.length,
				startCursor: null,
				endCursor: null,
				hasMoreTotalItems: false,
			},
		}),
	);
}

type OldestResponseGate = {
	promise: Promise<void>;
	resolve: () => void;
};

function createOldestResponseGate(): OldestResponseGate {
	let resolve = () => {};
	const promise = new Promise<void>((complete) => {
		resolve = complete;
	});

	return {promise, resolve};
}

function mockVariables(worker: SetupWorker) {
	const variable = createVariable({
		name: 'order',
		value: '"paid"',
		variableKey: VARIABLE_KEY,
		scopeKey: PROCESS_INSTANCE_ID,
		processInstanceKey: PROCESS_INSTANCE_ID,
	});

	worker.use(
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(createQueryVariablesByUserTaskResponse({items: [variable]})),
		}),
		mockGetVariableEndpoint({successResponse: HttpResponse.json(variable)}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
	);
}

function mockHistory(worker: SetupWorker, ascendingItems: VariableHistoryItem[]) {
	worker.use(
		mockQueryVariableHistoryEndpoint({
			schema: ascendingSortSchema,
			successResponse: historyResponse(ascendingItems),
			failureResponse: historyResponse([...ascendingItems].reverse()),
		}),
	);
}

function mockFilteredAndOldestDescending(
	worker: SetupWorker,
	schema: z.ZodType,
	filteredItems: VariableHistoryItem[],
	oldestUnfilteredItem: VariableHistoryItem,
	options: {waitForOldestResponse?: boolean; oldestResponseGate?: OldestResponseGate} = {},
) {
	const oldestResponseGate = options.oldestResponseGate ?? createOldestResponseGate();

	worker.use(
		http.post(endpoints.queryVariableHistory.getUrl(), async ({request}) => {
			const payload = await request.json();

			if (schema.safeParse(payload).success) {
				if (options.waitForOldestResponse) {
					await oldestResponseGate.promise;
				}
				return historyResponse(filteredItems);
			}

			if (oldestUnfilteredSchema.safeParse(payload).success) {
				oldestResponseGate.resolve();
				return historyResponse([oldestUnfilteredItem]);
			}

			return HttpResponse.json({}, {status: 400});
		}),
	);
}

function mockFilteredAndOldestAscending(
	worker: SetupWorker,
	schema: z.ZodType,
	filteredItems: VariableHistoryItem[],
	oldestUnfilteredItem: VariableHistoryItem,
	options: {waitForOldestResponse?: boolean; oldestResponseGate?: OldestResponseGate} = {},
) {
	const oldestResponseGate = options.oldestResponseGate ?? createOldestResponseGate();

	worker.use(
		http.post(endpoints.queryVariableHistory.getUrl(), async ({request}) => {
			const payload = await request.json();

			if (schema.safeParse(payload).success) {
				if (options.waitForOldestResponse) {
					await oldestResponseGate.promise;
				}
				return historyResponse(filteredItems);
			}

			if (oldestUnfilteredSchema.safeParse(payload).success) {
				oldestResponseGate.resolve();
				return historyResponse([oldestUnfilteredItem]);
			}

			return HttpResponse.json({}, {status: 400});
		}),
	);
}

function createRenderVariables({
	path,
	initialEntryBase,
	ProcessInstanceVariables,
}: {
	path: VariablesPath;
	initialEntryBase: VariablesEntryBase;
	ProcessInstanceVariables: React.ComponentType;
}) {
	return function renderVariables({
		search = '',
		state = 'COMPLETED',
	}: {search?: string; state?: ProcessInstance['state']} = {}) {
		const searchParams = new URLSearchParams(search);
		searchParams.set('enableVariableHistory', 'true');
		const initialEntry = `${initialEntryBase}/${PROCESS_INSTANCE_ID}/variables?${searchParams.toString()}`;

		function Variables() {
			const routeSearch = useRouterState({select: (routerState) => routerState.location.search});
			return (
				<div style={{height: '600px', display: 'flex', flexDirection: 'column'}}>
					<ProcessInstancePageProvider
						processInstanceId={PROCESS_INSTANCE_ID}
						processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, state})}
						search={processInstanceSearchSchema.parse(routeSearch)}
						modification={{state: initialModificationState, isModificationModeEnabled: false, dispatch: () => {}}}
					>
						<ProcessInstanceVariables />
					</ProcessInstancePageProvider>
				</div>
			);
		}

		return renderWithRouter(Variables, {
			path,
			initialEntry,
		});
	};
}

function runVariableHistoryMarkerTestSuite({
	path,
	initialEntryBase,
	ProcessInstanceVariables,
}: {
	path: VariablesPath;
	initialEntryBase: VariablesEntryBase;
	ProcessInstanceVariables: React.ComponentType;
}) {
	const renderVariables = createRenderVariables({path, initialEntryBase, ProcessInstanceVariables});
	const openHistory = async (worker: SetupWorker, items: VariableHistoryItem[]) => {
		mockVariables(worker);
		mockHistory(worker, items);
		const screen = await renderVariables();

		await userEvent.click(screen.getByRole('button', {name: 'View history of order'}));
		await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
		return screen;
	};

	describe('<VariableHistory /> earlier changes not recorded', () => {
		beforeEach(() => {
			storeSessionState('clientConfig', createSystemConfiguration());
		});

		afterEach(() => {
			clearSessionState('clientConfig');
		});

		it('should mark that earlier changes were not recorded and give a generic reason when no source is named', async ({
			worker,
		}) => {
			const screen = await openHistory(worker, [updated]);

			await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();
			await expect
				.element(
					screen.getByText(
						'Recording started after this variable was created, or this cluster does not record the source of those changes.',
					),
				)
				.toBeVisible();
		});

		it('should name unknown source when only unknown actor changes are not recorded', async ({worker}) => {
			storeSessionState(
				'clientConfig',
				createSystemConfiguration({variableHistory: {user: true, client: true, engine: true, unknown: false}}),
			);
			const screen = await openHistory(worker, [updated]);

			await expect
				.element(screen.getByText('Changes by unknown actors are not recorded on this cluster.'))
				.toBeVisible();
		});

		it('should not mark a gap when the oldest unfiltered change created the variable', async ({worker}) => {
			const screen = await openHistory(worker, [created, updated]);

			await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
			await expect.element(screen.getByText('Earlier changes not recorded')).not.toBeInTheDocument();
		});

		it('should keep the marker for a genuine oldest update in latest-first and oldest-first order', async ({
			worker,
		}) => {
			const screen = await openHistory(worker, [updated, reviewed]);

			await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();

			await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));

			await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();
		});

		it('should keep the marker visible when sort fails but previous-order rows stay on screen', async ({worker}) => {
			vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']}).setTimerTickMode('nextTimerAsync');
			mockVariables(worker);
			worker.use(
				mockQueryVariableHistoryEndpoint({
					schema: ascendingSortSchema,
					successResponse: HttpResponse.json({}, {status: 500}),
					failureResponse: historyResponse([reviewed, updated]),
				}),
			);
			const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});
			await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
			await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();

			await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));
			await vi.advanceTimersByTimeAsync(7000);

			await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();
			await expect.element(screen.getByText("Couldn't sort the changes. Showing the previous order.")).toBeVisible();
		});

		it.for([
			{
				name: 'element id filter',
				search: `?variableHistory=${VARIABLE_KEY}&variableHistoryElementId=task-1`,
				descendingSchema: descendingFilterByElementIdSchema,
				ascendingSchema: ascendingFilterByElementIdSchema,
				mockElement: (worker: SetupWorker) => worker,
			},
			{
				name: 'element instance filter',
				search: `?variableHistory=${VARIABLE_KEY}&variableHistoryElementInstanceKey=3001`,
				descendingSchema: descendingFilterByElementInstanceSchema,
				ascendingSchema: ascendingFilterByElementInstanceSchema,
				mockElement: (worker: SetupWorker) =>
					worker.use(
						mockGetElementInstanceEndpoint({
							successResponse: HttpResponse.json(
								createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'}),
							),
						}),
					),
			},
		] as const)(
			'should keep the empty filtered state visible without marker under $name',
			async ({search, descendingSchema, mockElement}, {worker}) => {
				mockVariables(worker);
				mockElement(worker);
				mockFilteredAndOldestDescending(worker, descendingSchema, [], updated);

				const screen = await renderVariables({search});
				await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
				await expect.element(screen.getByText('Earlier changes not recorded')).not.toBeInTheDocument();
				await expect.element(screen.getByRole('button', {name: 'Remove filter'})).toBeVisible();
			},
		);

		it.for([
			{
				name: 'element id filter',
				search: `?variableHistory=${VARIABLE_KEY}&variableHistoryElementId=task-1`,
				descendingSchema: descendingFilterByElementIdSchema,
				ascendingSchema: ascendingFilterByElementIdSchema,
				mockElement: (worker: SetupWorker) => worker,
			},
			{
				name: 'element instance filter',
				search: `?variableHistory=${VARIABLE_KEY}&variableHistoryElementInstanceKey=3001`,
				descendingSchema: descendingFilterByElementInstanceSchema,
				ascendingSchema: ascendingFilterByElementInstanceSchema,
				mockElement: (worker: SetupWorker) =>
					worker.use(
						mockGetElementInstanceEndpoint({
							successResponse: HttpResponse.json(
								createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'}),
							),
						}),
					),
			},
		] as const)(
			'should not show a false marker when the $name hides the create change in either sort order',
			async ({search, descendingSchema, ascendingSchema, mockElement}, {worker}) => {
				mockVariables(worker);
				mockElement(worker);
				const oldestResponseGate = createOldestResponseGate();
				mockFilteredAndOldestDescending(worker, descendingSchema, [newerFilteredUpdate, olderFilteredUpdate], created, {
					waitForOldestResponse: true,
					oldestResponseGate,
				});

				const screen = await renderVariables({search});
				await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
				await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
				await expect.element(screen.getByRole('row').nth(1)).toMatchTextContent('newer-filtered-change');
				await expect.element(screen.getByRole('row').nth(2)).toMatchTextContent('older-filtered-change');
				await expect.element(screen.getByText('Earlier changes not recorded')).not.toBeInTheDocument();

				mockFilteredAndOldestAscending(worker, ascendingSchema, [olderFilteredUpdate, newerFilteredUpdate], created, {
					waitForOldestResponse: true,
					oldestResponseGate,
				});
				await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));
				await expect.element(screen.getByRole('button', {name: 'Sort by time, currently oldest first'})).toBeVisible();
				await expect.element(screen.getByRole('row').nth(1)).toMatchTextContent('older-filtered-change');
				await expect.element(screen.getByRole('row').nth(2)).toMatchTextContent('newer-filtered-change');

				await expect.element(screen.getByText('Earlier changes not recorded')).not.toBeInTheDocument();
			},
		);

		it.for([
			{
				name: 'element id filter',
				search: `?variableHistory=${VARIABLE_KEY}&variableHistoryElementId=task-1`,
				descendingSchema: descendingFilterByElementIdSchema,
				ascendingSchema: ascendingFilterByElementIdSchema,
				mockElement: (worker: SetupWorker) => worker,
			},
			{
				name: 'element instance filter',
				search: `?variableHistory=${VARIABLE_KEY}&variableHistoryElementInstanceKey=3001`,
				descendingSchema: descendingFilterByElementInstanceSchema,
				ascendingSchema: ascendingFilterByElementInstanceSchema,
				mockElement: (worker: SetupWorker) =>
					worker.use(
						mockGetElementInstanceEndpoint({
							successResponse: HttpResponse.json(
								createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'}),
							),
						}),
					),
			},
		] as const)(
			'should keep the marker for a genuine oldest unfiltered update under $name in either sort order',
			async ({search, descendingSchema, ascendingSchema, mockElement}, {worker}) => {
				mockVariables(worker);
				mockElement(worker);
				mockFilteredAndOldestDescending(worker, descendingSchema, [reviewed], updated);

				const screen = await renderVariables({search});
				await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
				await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();

				mockFilteredAndOldestAscending(worker, ascendingSchema, [reviewed], updated);
				await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));

				await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();
			},
		);
	});
}

export {runVariableHistoryMarkerTestSuite};
