/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {afterEach, beforeAll, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {http, HttpResponse} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {z} from 'zod';
import {useRouterState} from '@tanstack/react-router';
import {
	endpoints,
	type GetSystemConfigurationResponseBody,
	type ProcessInstance,
	type VariableHistoryItem,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {preloadMonaco} from '#/vitest-modules/preload-monaco';
import {createEndpointMock} from '#/shared-test-modules/mock-endpoint';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetVariableEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createQueryVariablesByUserTaskResponse, createVariable} from '#/shared-test-modules/api-mocks/variables';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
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

afterEach(async () => {
	await cleanup();
	clearSessionState('clientConfig');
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

function historyResponse(items: Array<VariableHistoryItem | Record<string, unknown>>) {
	return HttpResponse.json(
		createPaginatedResponse({
			items,
			page: {totalItems: items.length, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);
}

function mockHistory(worker: SetupWorker, ascendingItems: VariableHistoryItem[]) {
	const itemsByKey = Object.fromEntries(ascendingItems.map((item) => [item.variableHistoryItemKey, item]));
	worker.use(
		mockQueryVariableHistoryEndpoint({
			schema: ascendingSortSchema,
			successResponse: historyResponse(ascendingItems),
			failureResponse: historyResponse([...ascendingItems].reverse()),
		}),
		http.get(endpoints.getVariableHistoryItem.getUrl({variableHistoryItemKey: ':variableHistoryItemKey'}), ({params}) =>
			HttpResponse.json(itemsByKey[String(params.variableHistoryItemKey)]),
		),
	);
}

function mockVariables(worker: SetupWorker, value = '{"status":"paid"}') {
	const variable = createVariable({
		name: 'order',
		value,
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

function renderVariables(
	search = '',
	configuration: Partial<GetSystemConfigurationResponseBody> = {},
	state: ProcessInstance['state'] = 'COMPLETED',
) {
	storeSessionState('clientConfig', createSystemConfiguration(configuration));

	function Variables() {
		const routeSearch = useRouterState({select: (state) => state.location.search});
		const [isModificationModeEnabled, setIsModificationModeEnabled] = useState(false);
		const [panelKey, setPanelKey] = useState(0);
		return (
			<div style={{height: '600px', display: 'flex', flexDirection: 'column'}}>
				<button type="button" onClick={() => setIsModificationModeEnabled(true)}>
					Enter modification mode
				</button>
				<button type="button" onClick={() => setPanelKey((key) => key + 1)}>
					Remount panel
				</button>
				<ProcessInstancePageProvider
					processInstanceId={PROCESS_INSTANCE_ID}
					processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, state})}
					search={processInstanceSearchSchema.parse(routeSearch)}
					modification={{state: initialModificationState, isModificationModeEnabled, dispatch: () => {}}}
					isVariableHistoryEnabled
				>
					<ProcessInstanceVariables key={panelKey} />
				</ProcessInstancePageProvider>
			</div>
		);
	}

	return renderWithRouter(Variables, {
		path: '/operate-preview/processes/$processInstanceId/variables',
		initialEntry: `/operate-preview/processes/${PROCESS_INSTANCE_ID}/variables${search}`,
	});
}

function mockStepSelection(worker: SetupWorker) {
	worker.use(
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstancesResponse([createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'})]),
			),
		}),
		mockGetElementInstanceEndpoint({
			successResponse: HttpResponse.json(createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'})),
		}),
	);
}

function mockFilteredHistory(
	worker: SetupWorker,
	filter: z.ZodType,
	filteredItems: VariableHistoryItem[],
	otherItems: VariableHistoryItem[],
) {
	worker.use(
		mockQueryVariableHistoryEndpoint({
			schema: z.object({filter}),
			successResponse: historyResponse(filteredItems),
			failureResponse: historyResponse(otherItems),
		}),
	);
}

async function openHistory(worker: SetupWorker, items: VariableHistoryItem[], configuration = {}) {
	mockVariables(worker);
	mockHistory(worker, items);
	const screen = await renderVariables('', configuration);
	await userEvent.click(screen.getByRole('button', {name: 'View history of order'}));
	await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
	return screen;
}

describe('<VariableHistory />', () => {
	beforeAll(preloadMonaco, 120_000);

	it('should open the history of a variable and focus its heading', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await expect.element(screen.getByRole('heading', {name: 'History of order'})).toHaveFocus();
		await expect.element(screen.getByText('Global')).toBeVisible();
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByRole('table', {name: 'Changes of order'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Time'})).toBeVisible();
	});

	it('should describe each change by step, actor and how it was made', async ({worker}) => {
		const screen = await openHistory(worker, [
			created,
			updated,
			createHistoryItem({
				variableHistoryItemKey: '3',
				actorType: 'USER',
				actorId: 'demo',
				variableOperationType: 'API',
			}),
			createHistoryItem({
				variableHistoryItemKey: '4',
				actorType: 'ENGINE',
				actorId: null,
				variableOperationType: 'OUTPUT_MAPPING',
				elementId: 'task-1',
			}),
			createHistoryItem({
				variableHistoryItemKey: '5',
				actorType: 'UNKNOWN',
				actorId: null,
				variableOperationType: 'MESSAGE_CORRELATION',
			}),
		]);

		const rows = screen.getByRole('row');
		await expect.element(rows.filter({hasText: 'AI agent · ai-client'})).toBeVisible();
		await expect.element(rows.filter({hasText: 'AI agent · ai-client'}).getByText('Job completed')).toBeVisible();
		await expect.element(rows.filter({hasText: 'shop-app'}).getByText('Client')).toBeVisible();
		await expect.element(rows.filter({hasText: 'shop-app'}).getByText('Instance created')).toBeVisible();
		await expect.element(rows.filter({hasText: 'demo'}).getByText('Variables set')).toBeVisible();
		await expect.element(rows.filter({hasText: 'Output mapping'}).getByText('Engine')).toBeVisible();
		await expect.element(rows.filter({hasText: 'Message correlated'}).getByText('Unknown')).toBeVisible();
		await expect.element(rows.filter({hasText: 'shop-app'}).getByText('—')).toBeVisible();
		await expect
			.element(rows.filter({hasText: 'ai-client'}).getByRole('button', {name: 'Review invoice'}))
			.toBeVisible();
	});

	it('should fall back to the raw operation type when it is not known', async ({worker}) => {
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: historyResponse([{...created, variableOperationType: 'FUTURE_OPERATION'}]),
			}),
		);
		const screen = await renderVariables(`?variableHistory=${VARIABLE_KEY}`);

		await expect.element(screen.getByRole('cell', {name: 'FUTURE_OPERATION'})).toBeVisible();
	});

	it('should show the newest change first and toggle to the oldest first', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await expect.element(screen.getByRole('row').nth(1).getByText('AI agent · ai-client')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Time'}));

		await expect.element(screen.getByRole('row').nth(1).getByText('shop-app')).toBeVisible();
	});

	it('should mark that earlier changes were not recorded when the oldest change is an update', async ({worker}) => {
		const screen = await openHistory(worker, [updated]);

		await expect.element(screen.getByText('Earlier changes not recorded')).toBeVisible();
		await expect.element(screen.getByText(/are not recorded on this cluster/)).not.toBeInTheDocument();
	});

	it('should name the sources this cluster does not record', async ({worker}) => {
		const screen = await openHistory(worker, [updated], {
			variableHistory: {user: true, client: false, engine: false, unknown: false},
		});

		await expect
			.element(
				screen.getByText(
					'Changes by clients (job workers, integrations) and the engine (mappings, scripts) are not recorded on this cluster.',
				),
			)
			.toBeVisible();
	});

	it('should not mark a gap when the oldest change created the variable', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByText('Earlier changes not recorded')).not.toBeInTheDocument();
	});

	it('should explain that no change was recorded', async ({worker}) => {
		const screen = await openHistory(worker, []);

		await expect.element(screen.getByText('No recorded changes')).toBeVisible();
	});

	it('should retry loading the history after an error', async ({worker}) => {
		mockVariables(worker);
		mockHistory(worker, [created]);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: HttpResponse.json(createProblemDetails(), {status: 500}),
				once: true,
			}),
		);
		const screen = await renderVariables(`?variableHistory=${VARIABLE_KEY}`);

		await expect.element(screen.getByText('Variable history could not be loaded')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();
	});

	it('should compare a change with the previous one', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'ai-client'})
				.getByRole('button', {name: /^Expand change by /}),
		);

		const previous = screen.getByRole('group', {name: 'Previous value'});
		const next = screen.getByRole('group', {name: 'New value'});
		await expect.element(screen.getByText('"new"', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('"paid"', {exact: true})).toBeVisible();
		await expect.element(previous.getByRole('button', {name: 'Copy to clipboard'})).toBeVisible();
		await expect.element(next.getByRole('button', {name: 'Copy to clipboard'})).toBeVisible();
		await expect.element(screen.getByText('3001')).toBeVisible();
	});

	it('should show the first change that created the variable as its initial value', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'shop-app'})
				.getByRole('button', {name: /^Expand change by /}),
		);

		await expect.element(screen.getByRole('group', {name: 'Previous value'}).getByText('Initial value')).toBeVisible();
	});

	it('should show that the value before the first recorded update is not recorded', async ({worker}) => {
		const screen = await openHistory(worker, [updated]);

		await userEvent.click(screen.getByRole('button', {name: /^Expand change by /}));

		await expect.element(screen.getByRole('group', {name: 'Previous value'}).getByText('Not recorded')).toBeVisible();
	});

	it('should show when a value is unavailable', async ({worker}) => {
		const screen = await openHistory(worker, [created, {...updated, value: ''}]);

		await expect
			.element(screen.getByRole('row').filter({hasText: 'ai-client'}).getByText('Value unavailable'))
			.toBeVisible();

		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'ai-client'})
				.getByRole('button', {name: /^Expand change by /}),
		);

		await expect.element(screen.getByRole('group', {name: 'New value'}).getByText('Value unavailable')).toBeVisible();
	});

	it('should explain a missing permission to read the history', async ({worker}) => {
		mockVariables(worker);
		worker.use(
			mockQueryVariableHistoryEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403, title: 'FORBIDDEN'}), {status: 403}),
			}),
		);
		const screen = await renderVariables(`?variableHistory=${VARIABLE_KEY}`);

		await expect.element(screen.getByText('Missing permissions to view this change')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Try again'})).not.toBeInTheDocument();
	});

	it('should explain a missing permission to read a change', async ({worker}) => {
		const screen = await openHistory(worker, [created]);
		worker.use(
			http.get(endpoints.getVariableHistoryItem.getUrl({variableHistoryItemKey: ':variableHistoryItemKey'}), () =>
				HttpResponse.json(createProblemDetails({status: 403, title: 'FORBIDDEN'}), {status: 403}),
			),
		);

		await userEvent.click(screen.getByRole('button', {name: /^Expand change by /}));

		await expect.element(screen.getByText('Missing permissions to view this change')).toBeVisible();
	});

	it('should open the full diff of a change', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);

		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'ai-client'})
				.getByRole('button', {name: /^Expand change by /}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Open full diff'}));

		await expect.element(screen.getByRole('dialog', {name: 'Changes of order'})).toBeVisible();
	});

	it('should go back to the variables and focus the history button of the variable', async ({worker}) => {
		const screen = await openHistory(worker, [created]);

		await userEvent.click(screen.getByRole('button', {name: 'Back to variables'}));

		await expect.element(screen.getByRole('button', {name: 'View history of order'})).toHaveFocus();
		await expect.element(screen.getByRole('heading', {name: 'History of order'})).not.toBeInTheDocument();
	});

	it('should keep the history open when a step is selected in the diagram', async ({worker}) => {
		worker.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryElementInstancesResponse([
						createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'}),
					]),
				),
			}),
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'})),
			}),
		);
		const screen = await openHistory(worker, [created, updated]);

		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));

		await expect.element(screen.getByRole('heading', {name: 'History of order'})).toBeVisible();
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
	});

	it('should focus the variable search when the variable is not in the selected scope after going back', async ({
		worker,
	}) => {
		const screen = await openHistory(worker, [created, updated]);
		worker.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryElementInstancesResponse([
						createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'}),
					]),
				),
			}),
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(createElementInstance({elementId: 'task-1', elementInstanceKey: '3001'})),
			}),
			mockQueryVariablesEndpoint({
				schema: z.object({filter: z.object({scopeKey: z.literal('3001')})}),
				successResponse: HttpResponse.json(
					createQueryVariablesByUserTaskResponse({
						items: [createVariable({name: 'invoice', variableKey: '9002', scopeKey: '3001'})],
					}),
				),
				failureResponse: HttpResponse.json(createQueryVariablesByUserTaskResponse({items: []})),
			}),
		);

		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Back to variables'}));

		await expect.element(screen.getByRole('button', {name: 'View history of invoice'})).toBeVisible();
		await expect.element(screen.getByRole('searchbox', {name: 'Search variables by name'})).toHaveFocus();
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
		const screen = await renderVariables('', {}, 'ACTIVE');
		await expect.element(screen.getByRole('button', {name: 'View history of order'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Edit variable order'}));

		await expect.element(screen.getByRole('button', {name: 'Save'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'View history of order'})).not.toBeInTheDocument();
	});

	it('should show the changes collapsed when the history is opened again', async ({worker}) => {
		const screen = await openHistory(worker, [created]);
		await userEvent.click(screen.getByRole('button', {name: /^Expand change by /}));
		await expect.element(screen.getByRole('group', {name: 'Previous value'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Back to variables'}));
		await userEvent.click(screen.getByRole('button', {name: 'View history of order'}));

		await expect.element(screen.getByRole('button', {name: /^Expand change by /})).toBeVisible();
		await expect.element(screen.getByRole('group', {name: 'Previous value'})).not.toBeInTheDocument();
	});

	it('should close the full diff with one Escape and focus its button again', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'ai-client'})
				.getByRole('button', {name: /^Expand change by /}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Open full diff'}));
		await expect.element(screen.getByRole('dialog', {name: 'Changes of order'})).toBeVisible();

		await userEvent.keyboard('{Escape}');

		await expect.element(screen.getByRole('button', {name: 'Open full diff'})).toHaveFocus();
		await expect.element(screen.getByRole('dialog', {name: 'Changes of order'})).not.toBeInTheDocument();
	});

	it('should show the initial value in the full diff without comparing it', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'shop-app'})
				.getByRole('button', {name: /^Expand change by /}),
		);

		await userEvent.click(screen.getByRole('button', {name: 'Open full diff'}));

		const dialog = screen.getByRole('dialog', {name: 'Changes of order'});
		await expect.element(dialog.getByText('Initial value')).toBeVisible();
		await expect.element(dialog.getByText('"new"', {exact: true})).toBeVisible();
	});

	it('should show only the changes at the selected step', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [updated], [updated, created]);

		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));

		await expect.element(screen.getByText('Filtered by: Review invoice')).toBeVisible();
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();
		await expect.element(screen.getByRole('row').filter({hasText: 'shop-app'})).not.toBeInTheDocument();
		await expect.element(screen.getByText('Earlier changes not recorded')).not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('button', {name: 'Show only changes at Review invoice'}))
			.not.toBeInTheDocument();
	});

	it('should keep the filter when another step is selected afterwards', async ({worker}) => {
		const atStep = createHistoryItem({
			variableHistoryItemKey: '3',
			elementId: 'task-1',
			actorId: 'demo',
			value: '{"status":"checked"}',
		});
		const screen = await openHistory(worker, [created, updated, atStep]);
		mockStepSelection(worker);
		mockFilteredHistory(
			worker,
			z.object({elementId: z.literal('task-1')}),
			[atStep, updated],
			[atStep, updated, created],
		);

		await userEvent.click(
			screen.getByRole('row').filter({hasText: 'demo'}).getByRole('button', {name: 'Review invoice'}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();

		await userEvent.click(
			screen.getByRole('row').filter({hasText: 'ai-client'}).getByRole('button', {name: 'Review invoice'}),
		);

		await expect.element(screen.getByRole('button', {name: 'Show only changes at Review invoice'})).toBeVisible();
		await expect.element(screen.getByText('Filtered by: Review invoice')).toBeVisible();
		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByRole('row').filter({hasText: 'shop-app'})).not.toBeInTheDocument();
	});

	it('should compare a filtered change with the previous change of the whole history', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [updated], [created, updated]);
		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: /^Expand change by /}));

		await expect.element(screen.getByText('"new"', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('"paid"', {exact: true})).toBeVisible();
	});

	it('should explain that no change was recorded at the filtered step', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [], [updated, created]);

		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));

		await expect.element(screen.getByText('No recorded changes at Review invoice')).toBeVisible();
		await expect.element(screen.getByText('Filtered by: Review invoice')).toBeVisible();
	});

	it('should show all changes again when the filter is removed', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [updated], [updated, created]);
		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Remove filter'}));

		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByText('Filtered by: Review invoice')).not.toBeInTheDocument();
	});

	it('should clear the filter when going back to the variables', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [updated], [updated, created]);
		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Back to variables'}));
		await userEvent.click(screen.getByRole('button', {name: 'View history of order'}));

		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByText('Filtered by: Review invoice')).not.toBeInTheDocument();
	});

	it('should focus the remove filter button after filtering by the selected step', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [updated], [updated, created]);
		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));

		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));

		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Remove filter'})).toHaveFocus();
	});

	it('should focus the filter button after removing the filter while a step is selected', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		mockStepSelection(worker);
		mockFilteredHistory(worker, z.object({elementInstanceKey: z.literal('3001')}), [updated], [updated, created]);
		await userEvent.click(screen.getByRole('button', {name: 'Review invoice'}));
		await userEvent.click(screen.getByRole('button', {name: 'Show only changes at Review invoice'}));
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Remove filter'}));

		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Show only changes at Review invoice'})).toHaveFocus();
	});

	it('should focus the heading after removing the filter when no step is selected', async ({worker}) => {
		mockVariables(worker);
		mockHistory(worker, [created, updated]);
		mockFilteredHistory(worker, z.object({elementId: z.literal('task-1')}), [updated], [updated, created]);
		const screen = await renderVariables(`?variableHistory=${VARIABLE_KEY}&historyElementId=task-1`);
		await expect.element(screen.getByText('1 of 1 change')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Remove filter'}));

		await expect.element(screen.getByText('2 of 2 changes')).toBeVisible();
		await expect.element(screen.getByRole('heading', {name: 'History of order'})).toHaveFocus();
	});

	it('should keep the scroll position when the panel is mounted again', async ({worker}) => {
		const items = Array.from({length: 40}, (_, index) =>
			createHistoryItem({
				variableHistoryItemKey: String(index + 1),
				actorId: `client-${String(index).padStart(2, '0')}`,
			}),
		);
		const screen = await openHistory(worker, items);
		await userEvent.hover(screen.getByRole('row').filter({hasText: 'client-00'}));
		await expect.element(screen.getByRole('row').filter({hasText: 'client-39'})).not.toBeInViewport();

		await userEvent.click(screen.getByRole('button', {name: 'Remount panel'}));

		await expect.element(screen.getByRole('row').filter({hasText: 'client-00'})).toBeInViewport();
		await expect.element(screen.getByRole('row').filter({hasText: 'client-39'})).not.toBeInViewport();
	});

	it('should keep the expanded changes when the panel is mounted again', async ({worker}) => {
		const screen = await openHistory(worker, [created, updated]);
		await userEvent.click(
			screen
				.getByRole('row')
				.filter({hasText: 'ai-client'})
				.getByRole('button', {name: /^Expand change by Review invoice at /}),
		);
		await expect.element(screen.getByRole('group', {name: 'Previous value'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Remount panel'}));

		await expect
			.element(
				screen
					.getByRole('row')
					.filter({hasText: 'ai-client'})
					.getByRole('button', {name: /^Collapse change by Review invoice at /}),
			)
			.toBeVisible();
		await expect.element(screen.getByRole('group', {name: 'Previous value'})).toBeVisible();
		await expect
			.element(
				screen
					.getByRole('row')
					.filter({hasText: 'shop-app'})
					.getByRole('button', {name: /^Expand change by /}),
			)
			.toBeVisible();
	});

	it('should name the expand button of a change after its actor and time', async ({worker}) => {
		const screen = await openHistory(worker, [created]);

		await userEvent.click(
			screen.getByRole('button', {name: /^Expand change by shop-app at \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/}),
		);

		await expect
			.element(
				screen.getByRole('button', {name: /^Collapse change by shop-app at \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/}),
			)
			.toBeVisible();
	});
});
