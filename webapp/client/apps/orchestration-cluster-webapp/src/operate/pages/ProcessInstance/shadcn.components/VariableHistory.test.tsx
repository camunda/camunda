/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent, type Locator} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {z} from 'zod';
import {useRouterState} from '@tanstack/react-router';
import {endpoints, type ProcessInstance, type VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {createEndpointMock} from '#/shared-test-modules/mock-endpoint';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetVariableEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createElementInstance} from '#/shared-test-modules/api-mocks/element-instances';
import {createQueryVariablesByUserTaskResponse, createVariable} from '#/shared-test-modules/api-mocks/variables';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {ProcessInstancePageProvider} from '../ProcessInstancePageProvider';
import {ProcessInstanceVariables} from './ProcessInstanceVariables';
import {processInstanceSearchSchema} from '../processInstanceSearch';
import {initialModificationState} from '../modifications/modificationReducer';

const PROCESS_INSTANCE_ID = '2251799813685280';
const VARIABLE_KEY = '9001';

const mockQueryVariableHistoryEndpoint = createEndpointMock({
	endpoint: endpoints.queryVariableHistory.getUrl(),
	method: endpoints.queryVariableHistory.method,
});

const ascendingSortSchema = z.object({sort: z.tuple([z.object({order: z.literal('ASC')})])});
const nextPageSchema = z.object({page: z.object({after: z.literal('cursor-2')})});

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
const firstPage = Array.from({length: 30}, (_, index) =>
	createHistoryItem({variableHistoryItemKey: String(100 - index), actorId: `user-${index}`}),
);

function historyResponse(
	items: Array<VariableHistoryItem | Record<string, unknown>>,
	page: {totalItems?: number; endCursor?: string | null} = {},
) {
	return HttpResponse.json(
		createPaginatedResponse({
			items,
			page: {
				totalItems: page.totalItems ?? items.length,
				startCursor: null,
				endCursor: page.endCursor ?? null,
				hasMoreTotalItems: false,
			},
		}),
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

function mockVariables(worker: SetupWorker, scopeKey = PROCESS_INSTANCE_ID) {
	const variable = createVariable({
		name: 'order',
		value: '{"status":"paid"}',
		variableKey: VARIABLE_KEY,
		scopeKey,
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

function renderVariables({
	search = '',
	state = 'COMPLETED',
	isVariableHistoryEnabled = true,
}: {search?: string; state?: ProcessInstance['state']; isVariableHistoryEnabled?: boolean} = {}) {
	function Variables() {
		const routeSearch = useRouterState({select: (state) => state.location.search});
		const [isModificationModeEnabled, setIsModificationModeEnabled] = useState(false);
		return (
			<div style={{height: '600px', display: 'flex', flexDirection: 'column'}}>
				<button type="button" onClick={() => setIsModificationModeEnabled(true)}>
					Enter modification mode
				</button>
				<ProcessInstancePageProvider
					processInstanceId={PROCESS_INSTANCE_ID}
					processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, state})}
					search={processInstanceSearchSchema.parse(routeSearch)}
					modification={{state: initialModificationState, isModificationModeEnabled, dispatch: () => {}}}
					isVariableHistoryEnabled={isVariableHistoryEnabled}
				>
					<ProcessInstanceVariables />
				</ProcessInstancePageProvider>
			</div>
		);
	}

	return renderWithRouter(Variables, {
		path: '/operate-preview/processes/$processInstanceId/variables',
		initialEntry: `/operate-preview/processes/${PROCESS_INSTANCE_ID}/variables${search}`,
	});
}

async function advanceUntilVisible(locator: Locator) {
	await expect
		.poll(
			async () => {
				await vi.advanceTimersByTimeAsync(1000);
				return locator.elements().length;
			},
			{timeout: 5000},
		)
		.toBeGreaterThan(0);
}

async function openHistory(worker: SetupWorker, items: VariableHistoryItem[]) {
	mockVariables(worker);
	mockHistory(worker, items);
	const screen = await renderVariables();
	await userEvent.click(screen.getByRole('button', {name: 'View history of order'}));
	await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
	return screen;
}

describe('<VariableHistory />', () => {
	it('should not offer the history when the feature is off', async ({worker}) => {
		mockVariables(worker);
		const screen = await renderVariables({isVariableHistoryEnabled: false});

		await expect.element(screen.getByText('order', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'View history of order'})).not.toBeInTheDocument();
	});

	it('should open the history of a variable, keep it in the URL and focus its heading', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await expect.element(screen.getByRole('heading', {name: 'History of order'})).toHaveFocus();
		await expect.element(screen.getByText('Global')).toBeVisible();
		await expect.element(screen.getByText('{"status":"paid"}').first()).toBeVisible();
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByRole('table', {name: 'Changes of order'})).toBeVisible();
		await expect.poll(() => screen.router.state.location.search).toMatchObject({variableHistory: VARIABLE_KEY});
	});

	it('should open the history from the URL', async ({worker}) => {
		mockVariables(worker);
		mockHistory(worker, [created]);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});

		await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();
	});

	it('should name the element scope of a local variable', async ({worker}) => {
		mockVariables(worker, '3001');
		mockHistory(worker, [created]);
		worker.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'})),
			}),
		);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});

		await expect.element(screen.getByText('Local · Review invoice')).toBeVisible();
	});

	it('should describe each change by element, actor, operation, value and time', async ({worker}) => {
		const screen = await openHistory(worker, [
			created,
			updated,
			reviewed,
			createHistoryItem({
				variableHistoryItemKey: '4',
				actorType: 'ENGINE',
				actorId: null,
				variableOperationType: 'OUTPUT_MAPPING',
				elementId: 'task-2',
			}),
			createHistoryItem({
				variableHistoryItemKey: '5',
				actorType: 'UNKNOWN',
				actorId: null,
				variableOperationType: 'MESSAGE_CORRELATION',
			}),
		]);

		const rows = screen.getByRole('row');
		const agentRow = rows.filter({hasText: 'AI agent · ai-client'});
		await expect.element(agentRow.getByRole('cell', {name: 'task-1'})).toBeVisible();
		await expect.element(agentRow.getByText('Review invoice')).toBeVisible();
		await expect.element(agentRow.getByText('Job completed')).toBeVisible();
		await expect.element(agentRow.getByText('{"status":"paid"}')).toBeVisible();
		await expect.element(agentRow.getByText('2026-01-01')).toBeVisible();
		await expect.element(rows.filter({hasText: 'shop-app'}).getByText('Client')).toBeVisible();
		await expect.element(rows.filter({hasText: 'shop-app'}).getByText('Instance created')).toBeVisible();
		await expect.element(rows.filter({hasText: 'shop-app'}).getByRole('cell', {name: '—'})).toBeVisible();
		await expect.element(rows.filter({hasText: 'demo'}).getByText('Variables set')).toBeVisible();
		await expect.element(rows.filter({hasText: 'Output mapping'}).getByRole('cell', {name: 'task-2'})).toBeVisible();
		await expect.element(rows.filter({hasText: 'Output mapping'}).getByText('Engine')).toBeVisible();
		await expect.element(rows.filter({hasText: 'Message correlated'}).getByText('Unknown')).toBeVisible();
	});

	it('should fall back to the raw operation type when it is not known', async ({worker}) => {
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: historyResponse([{...created, variableOperationType: 'FUTURE_OPERATION'}]),
			}),
		);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});

		await expect.element(screen.getByRole('cell', {name: 'FUTURE_OPERATION'})).toBeVisible();
	});

	it('should show the latest change first and sort the oldest first', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await expect.element(screen.getByRole('row').nth(1).getByText('ai-client', {exact: false})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));

		await expect.element(screen.getByRole('row').nth(1).getByText('shop-app')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Sort by time, currently oldest first'})).toBeVisible();
	});

	it('should keep the rows and the focus on the sort control while the new order loads', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		await expect.element(screen.getByRole('row').nth(1).getByText('ai-client', {exact: false})).toBeVisible();
		worker.use(
			mockQueryVariableHistoryEndpoint({
				schema: ascendingSortSchema,
				successResponse: historyResponse([created, updated]),
				failureResponse: historyResponse([updated, created]),
				delay: 'infinite',
			}),
		);

		await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));

		await expect.element(screen.getByRole('button', {name: 'Sort by time, currently oldest first'})).toHaveFocus();
		await expect.element(screen.getByRole('row').nth(1).getByText('ai-client', {exact: false})).toBeVisible();
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
	});

	it('should explain that no change was recorded', async ({worker}) => {
		const screen = await openHistory(worker, []);

		await expect.element(screen.getByText('No recorded changes')).toBeVisible();
		await expect
			.element(screen.getByText("This cluster hasn't recorded any changes to this variable.", {exact: false}))
			.toBeVisible();
	});

	it('should retry loading the history after an error', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: HttpResponse.json(createProblemDetails(), {status: 500}),
			}),
		);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});

		await advanceUntilVisible(screen.getByText("Couldn't load the history of this variable"));

		mockHistory(worker, [created]);
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();
	});

	it('should explain a missing permission to read the history', async ({worker}) => {
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403, title: 'FORBIDDEN'}), {status: 403}),
			}),
		);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});

		await expect
			.element(screen.getByText("You don't have permission to view the history of this variable"))
			.toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Try again'})).not.toBeInTheDocument();
	});

	it('should explain a missing permission without retrying the request', async ({worker}) => {
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403, title: 'FORBIDDEN'}), {status: 403}),
			}),
		);
		const historyRequests: string[] = [];
		const onRequest = ({request}: {request: Request}) => {
			if (request.url.includes('/variables/history/search')) {
				historyRequests.push(request.url);
			}
		};
		worker.events.on('request:start', onRequest);
		try {
			const screen = await renderVariables();
			screen.queryClient.setDefaultOptions({queries: {retry: 3}});
			await userEvent.click(screen.getByRole('button', {name: 'View history of order'}));

			await expect
				.element(screen.getByText("You don't have permission to view the history of this variable"))
				.toBeVisible();
			expect(historyRequests).toHaveLength(1);
		} finally {
			worker.events.removeListener('request:start', onRequest);
		}
	});

	it('should load the next page of changes on scroll', async ({worker}) => {
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				schema: nextPageSchema,
				successResponse: historyResponse([created], {totalItems: 31}),
				failureResponse: historyResponse(firstPage, {totalItems: 31, endCursor: 'cursor-2'}),
			}),
		);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});
		await expect.element(screen.getByText('30 of 31 changes')).toBeVisible();

		await userEvent.wheel(screen.getByRole('table', {name: 'Changes of order'}), {delta: {y: 5000}});

		await expect.element(screen.getByText('31 of 31 changes')).toBeVisible();
		await expect.element(screen.getByRole('row').filter({hasText: 'shop-app'})).toBeInTheDocument();
	});

	it('should keep the loaded changes when the next page fails and load it again', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				schema: nextPageSchema,
				successResponse: HttpResponse.json(createProblemDetails(), {status: 500}),
				failureResponse: historyResponse(firstPage, {totalItems: 31, endCursor: 'cursor-2'}),
			}),
		);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`});
		await expect.element(screen.getByText('30 of 31 changes')).toBeVisible();

		await userEvent.wheel(screen.getByRole('table', {name: 'Changes of order'}), {delta: {y: 5000}});

		await advanceUntilVisible(screen.getByText("Couldn't load more changes"));
		await expect.element(screen.getByText('30 of 31 changes')).toBeVisible();
		await expect.element(screen.getByRole('row').filter({hasText: 'user-29'})).toBeInTheDocument();

		worker.use(
			mockQueryVariableHistoryEndpoint({
				schema: nextPageSchema,
				successResponse: historyResponse([created], {totalItems: 31}),
				failureResponse: historyResponse(firstPage, {totalItems: 31, endCursor: 'cursor-2'}),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('31 of 31 changes')).toBeVisible();
		await expect.element(screen.getByText("Couldn't load more changes")).not.toBeInTheDocument();
	});

	it('should keep the loaded changes when a refresh fails and refresh again', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval', 'setTimeout', 'clearTimeout']});
		mockVariables(worker);
		mockHistory(worker, [created, updated]);
		const screen = await renderVariables({search: `?variableHistory=${VARIABLE_KEY}`, state: 'ACTIVE'});
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: HttpResponse.json(createProblemDetails(), {status: 500}),
			}),
		);

		await vi.advanceTimersByTimeAsync(5000);

		await advanceUntilVisible(screen.getByText("Couldn't refresh the changes"));
		await expect.element(screen.getByRole('row').filter({hasText: 'ai-client'})).toBeVisible();

		mockHistory(worker, [created, updated, reviewed]);
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('3 of 3 changes')).toBeVisible();
		await expect.element(screen.getByText("Couldn't refresh the changes")).not.toBeInTheDocument();
	});

	it('should go back to the variables and focus the history button of the variable', async ({worker}) => {
		const screen = await openHistory(worker, [created]);

		await userEvent.click(screen.getByRole('button', {name: 'Back to variables'}));

		await expect.element(screen.getByRole('button', {name: 'View history of order'})).toHaveFocus();
		await expect.element(screen.getByRole('heading', {name: 'History of order'})).not.toBeInTheDocument();
		await expect.poll(() => screen.router.state.location.search).not.toHaveProperty('variableHistory');
	});

	it('should leave the sort of the other tabs untouched when sorting the history and going back', async ({worker}) => {
		mockVariables(worker);
		mockHistory(worker, [created, updated]);
		const screen = await renderVariables({search: `?sort=incidentsSort&variableHistory=${VARIABLE_KEY}`});
		await expect.element(screen.getByRole('row').nth(1).getByText('ai-client', {exact: false})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Sort by time, currently latest first'}));

		await expect
			.poll(() => screen.router.state.location.search)
			.toMatchObject({sort: 'incidentsSort', variableHistorySort: 'ASC'});

		await userEvent.click(screen.getByRole('button', {name: 'Back to variables'}));

		await expect.element(screen.getByRole('button', {name: 'View history of order'})).toBeVisible();
		expect(screen.router.state.location.search).toEqual({sort: 'incidentsSort'});
	});

	it('should hide the history button in modification mode', async ({worker}) => {
		mockVariables(worker);
		const screen = await renderVariables();
		await expect.element(screen.getByRole('button', {name: 'View history of order'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Enter modification mode'}));

		await expect.element(screen.getByRole('button', {name: 'View history of order'})).not.toBeInTheDocument();
	});

	it('should hide the history button of a variable while it is edited', async ({worker}) => {
		mockVariables(worker);
		const screen = await renderVariables({state: 'ACTIVE'});
		await expect.element(screen.getByRole('button', {name: 'View history of order'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Edit variable order'}));

		await expect.element(screen.getByRole('button', {name: 'Save'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'View history of order'})).not.toBeInTheDocument();
	});
});
