/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {afterEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import type {ElementInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import type {SetupWorker} from 'msw/browser';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryElementInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {ProcessInstancePageProvider} from '../ProcessInstancePageProvider';
import {processInstanceSearchSchema} from '../processInstanceSearch';
import {useRouterState} from '@tanstack/react-router';
import {createModificationState} from '../modifications/mocks';
import {InstanceHistory} from './InstanceHistory';

const instance = createProcessInstance({processDefinitionName: 'Order process'});
const path = '/operate/processes/$processInstanceId/variables';
const subprocess = createElementInstance({
	elementId: 'subprocess',
	elementInstanceKey: '2251799813800101',
	elementName: 'Subprocess',
	type: 'SUB_PROCESS',
	state: 'COMPLETED',
	endDate: '2026-01-15T11:00:00.000Z',
});
const leaf = createElementInstance({
	elementId: 'leaf',
	elementInstanceKey: '2251799813800102',
	elementName: 'Leaf task',
	state: 'ACTIVE',
});
const nested = createElementInstance({
	elementId: 'nested',
	elementInstanceKey: '2251799813800103',
	elementName: 'Nested task',
	hasIncident: true,
});
const otherProcessInstanceId = '2251799813800999';
const pagedItems = Array.from({length: 150}, (_, index) =>
	createElementInstance({
		elementId: `task-${index}`,
		elementInstanceKey: String(2251799813900000 + index),
		elementName: `Task ${index}`,
	}),
);
const otherPagedItems = Array.from({length: 150}, (_, index) =>
	createElementInstance({
		processInstanceKey: otherProcessInstanceId,
		elementId: `other-task-${index}`,
		elementInstanceKey: String(2251799813910000 + index),
		elementName: `Other task ${index}`,
	}),
);

afterEach(async () => {
	await cleanup();
	localStorage.clear();
});

function Harness() {
	const search = useRouterState({select: (state) => state.location.search});
	return (
		<ProcessInstancePageProvider
			processInstanceId={instance.processInstanceKey}
			processInstance={instance}
			search={processInstanceSearchSchema.parse(search)}
		>
			<InstanceHistory />
		</ProcessInstancePageProvider>
	);
}

function ModificationHarness() {
	const search = useRouterState({select: (state) => state.location.search});
	return (
		<ProcessInstancePageProvider
			processInstanceId={instance.processInstanceKey}
			processInstance={instance}
			search={processInstanceSearchSchema.parse(search)}
			modification={{state: createModificationState([]), isModificationModeEnabled: true, dispatch: () => {}}}
		>
			<InstanceHistory />
		</ProcessInstancePageProvider>
	);
}

function SwitchingHarness() {
	const search = useRouterState({select: (state) => state.location.search});
	const [processInstanceId, setProcessInstanceId] = useState(instance.processInstanceKey);
	return (
		<div style={{height: '320px'}} className="flex flex-col">
			<ProcessInstancePageProvider
				processInstanceId={processInstanceId}
				processInstance={createProcessInstance({
					processInstanceKey: processInstanceId,
					processDefinitionName: 'Order process',
					state: processInstanceId === instance.processInstanceKey ? 'COMPLETED' : 'ACTIVE',
				})}
				search={processInstanceSearchSchema.parse(search)}
			>
				<InstanceHistory />
				<button type="button" onClick={() => setProcessInstanceId(otherProcessInstanceId)}>
					Open other instance
				</button>
			</ProcessInstancePageProvider>
		</div>
	);
}

type RenderOptions = {
	query?: string;
	batchItems?: object;
	handlers?: ReturnType<typeof mockQueryElementInstancesEndpoint>[];
};

function scopedElementInstances(
	scopeKey: string,
	scopeItems: ElementInstance[],
	otherItems: ElementInstance[] = [nested],
) {
	return mockQueryElementInstancesEndpoint({
		schema: z.object({filter: z.object({elementInstanceScopeKey: z.literal(scopeKey)})}),
		successResponse: HttpResponse.json(createQueryElementInstancesResponse(scopeItems)),
		failureResponse: HttpResponse.json(createQueryElementInstancesResponse(otherItems)),
	});
}

function renderHistory(
	worker: SetupWorker,
	{query = '', batchItems = createQueryElementInstancesResponse(), handlers = []}: RenderOptions = {},
) {
	worker.use(
		...handlers,
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
		mockQueryBatchOperationItemsEndpoint({successResponse: HttpResponse.json(batchItems)}),
		mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(leaf)}),
		scopedElementInstances(instance.processInstanceKey, [subprocess, leaf]),
	);
	return renderWithRouter(Harness, {
		path,
		initialEntry: `/operate/processes/${instance.processInstanceKey}/variables${query}`,
	});
}

function renderSwitchingPagedHistory(worker: SetupWorker) {
	worker.use(
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
		mockQueryBatchOperationItemsEndpoint({successResponse: HttpResponse.json(createQueryElementInstancesResponse())}),
		mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(pagedItems[0])}),
		mockQueryElementInstancesEndpoint({
			schema: z.object({
				filter: z.object({elementInstanceScopeKey: z.literal(instance.processInstanceKey)}),
				page: z.object({from: z.literal(0)}),
			}),
			successResponse: HttpResponse.json(createQueryElementInstancesResponse(pagedItems.slice(50, 150), 150)),
			failureResponse: HttpResponse.json(createQueryElementInstancesResponse()),
		}),
		mockQueryElementInstancesEndpoint({
			schema: z.object({
				filter: z.object({elementInstanceScopeKey: z.literal(otherProcessInstanceId)}),
				page: z.object({from: z.literal(0)}),
			}),
			successResponse: HttpResponse.json(createQueryElementInstancesResponse(otherPagedItems.slice(0, 100), 150)),
			failureResponse: HttpResponse.json(createQueryElementInstancesResponse()),
		}),
	);
	return renderWithRouter(SwitchingHarness, {
		path,
		initialEntry: `/operate/processes/${instance.processInstanceKey}/variables`,
	});
}

describe('InstanceHistory (design system)', () => {
	it('should render the process root with its top-level elements', async ({worker}) => {
		const screen = await renderHistory(worker);

		await expect.element(screen.getByRole('treeitem', {name: /Order process/})).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Subprocess/})).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Leaf task/})).toBeVisible();
	});

	it('should render state icons for root and nested history rows', async ({worker}) => {
		const screen = await renderHistory(worker);
		const rootRow = screen.getByRole('treeitem', {name: /Order process/});
		const subprocessRow = screen.getByRole('treeitem', {name: /Subprocess/});

		await userEvent.click(subprocessRow);
		await userEvent.keyboard('{ArrowRight}');
		const nestedRow = screen.getByRole('treeitem', {name: /Nested task/});

		await expect.element(rootRow.getByTestId('ACTIVE-icon')).toBeVisible();
		await expect.element(subprocessRow.getByTestId('COMPLETED-icon')).toBeVisible();
		await expect.element(nestedRow.getByTestId('INCIDENT-icon')).toBeVisible();
	});

	it('should load and show the children of a sub process when it is expanded', async ({worker}) => {
		const screen = await renderHistory(worker);

		await userEvent.click(screen.getByRole('treeitem', {name: /Subprocess/}));
		await userEvent.keyboard('{ArrowRight}');

		await expect.element(screen.getByRole('treeitem', {name: /Nested task/})).toBeVisible();
	});

	it('should name the loading placeholder of a sub process and keep it out of keyboard navigation', async ({
		worker,
	}) => {
		const screen = await renderHistory(worker);
		await expect.element(screen.getByRole('treeitem', {name: /Subprocess/})).toBeVisible();
		worker.use(mockQueryElementInstancesEndpoint({successResponse: HttpResponse.json({}), delay: 'infinite'}));

		await userEvent.click(screen.getByRole('treeitem', {name: /Subprocess/}));
		await userEvent.keyboard('{ArrowRight}');

		await expect
			.element(screen.getByRole('treeitem', {name: 'Loading more elements'}))
			.toHaveAttribute('aria-disabled', 'true');
	});

	it('should select the clicked element', async ({worker}) => {
		const screen = await renderHistory(worker);

		await userEvent.click(screen.getByRole('treeitem', {name: /Leaf task/}));

		await expect.element(screen.getByRole('treeitem', {name: /Leaf task/})).toHaveAttribute('aria-selected', 'true');
	});

	it('should show end dates only when the timestamps switch is on', async ({worker}) => {
		const screen = await renderHistory(worker);
		await expect.element(screen.getByRole('treeitem', {name: /Subprocess/})).toBeVisible();
		await expect.element(screen.getByText('2026-01-15', {exact: false})).not.toBeInTheDocument();

		await userEvent.click(screen.getByRole('switch', {name: 'End date'}));

		await expect.element(screen.getByText('2026-01-15', {exact: false})).toBeVisible();
	});

	it('should list only matching elements when a status filter is applied', async ({worker}) => {
		const screen = await renderHistory(worker, {query: '?elementStatus=incidents'});

		await expect.element(screen.getByText('1 matching element')).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Nested task/})).toBeVisible();
	});

	it('should offer a retry when the history cannot be fetched', async ({worker}) => {
		const screen = await renderHistory(worker, {
			handlers: [mockQueryElementInstancesEndpoint({successResponse: new HttpResponse(null, {status: 500})})],
		});

		await expect.element(screen.getByText('Instance history could not be fetched. Please refresh.')).toBeVisible();
		await expect.element(screen.getByRole('alert').getByRole('button', {name: 'Try again'})).toBeVisible();
	});

	it('should switch to filtered results after typing in the search field', async ({worker}) => {
		const screen = await renderHistory(worker);
		await expect.element(screen.getByRole('treeitem', {name: /Leaf task/})).toBeVisible();

		await userEvent.fill(screen.getByRole('searchbox', {name: 'Search instance history'}), 'nested');

		await expect.element(screen.getByText('1 matching element')).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Leaf task/})).not.toBeInTheDocument();
	});

	it('should filter by status through the status filter', async ({worker}) => {
		const screen = await renderHistory(worker);
		await expect.element(screen.getByRole('radio', {name: 'All'})).toBeChecked();

		await userEvent.click(screen.getByRole('radio', {name: 'Incidents'}));

		await expect.element(screen.getByRole('radio', {name: 'Incidents'})).toBeChecked();
		await expect.element(screen.getByText('1 matching element')).toBeVisible();
		await expect.element(screen.getByText('1 matching element')).toHaveAttribute('aria-live', 'polite');
	});

	it('should show a forbidden message when the history is not accessible', async ({worker}) => {
		const screen = await renderHistory(worker, {
			handlers: [mockQueryElementInstancesEndpoint({successResponse: new HttpResponse(null, {status: 403})})],
		});

		await expect.element(screen.getByText('You do not have permission to view instance history')).toBeVisible();
		await expect.element(screen.getByRole('searchbox', {name: 'Search instance history'})).not.toBeInTheDocument();
	});

	it('should toggle the sort order and reload the history', async ({worker}) => {
		const screen = await renderHistory(worker);
		await expect.element(screen.getByRole('treeitem', {name: /Subprocess/})).toBeVisible();
		worker.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryElementInstancesResponse([leaf])),
			}),
		);

		await userEvent.click(screen.getByRole('button', {name: 'Latest first'}));

		await expect.element(screen.getByRole('button', {name: 'Oldest first'})).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Subprocess/})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('treeitem', {name: /Leaf task/})).toBeVisible();
	});

	it('should show the migrated badge on the process root', async ({worker}) => {
		const screen = await renderHistory(worker, {
			batchItems: {
				items: [{processedDate: '2026-02-01T12:00:00.000Z'}],
				page: {totalItems: 1, hasMoreTotalItems: false, startCursor: null, endCursor: null},
			},
		});

		await expect.element(screen.getByText('Migrated 2026-02-01', {exact: false})).toBeVisible();
	});

	it('should not show the migrated badge when the instance was never migrated', async ({worker}) => {
		const screen = await renderHistory(worker);
		await expect.element(screen.getByRole('treeitem', {name: /Order process/})).toBeVisible();

		await expect.element(screen.getByText('Migrated', {exact: false})).not.toBeInTheDocument();
	});

	it('should select a multi instance body', async ({worker}) => {
		const multiInstance = createElementInstance({
			elementId: 'multi',
			elementInstanceKey: '2251799813800104',
			elementName: 'Multi task',
			type: 'MULTI_INSTANCE_BODY',
		});
		const screen = await renderHistory(worker, {
			handlers: [scopedElementInstances(instance.processInstanceKey, [multiInstance])],
		});

		await userEvent.click(screen.getByRole('treeitem', {name: 'active state Multi task (Multi Instance)'}));

		await expect
			.element(screen.getByRole('treeitem', {name: 'active state Multi task (Multi Instance)'}))
			.toHaveAttribute('aria-selected', 'true');
	});

	it('should explain a failed search and retry it on request', async ({worker}) => {
		const screen = await renderHistory(worker, {
			query: '?elementStatus=incidents',
			handlers: [
				mockQueryElementInstancesEndpoint({successResponse: new HttpResponse(null, {status: 500}), once: true}),
			],
		});
		await expect.element(screen.getByText('Search results could not be fetched')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('1 matching element')).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Nested task/})).toBeVisible();
	});

	it('should start the next instance from the top after paging', async ({worker}) => {
		const screen = await renderSwitchingPagedHistory(worker);
		await expect.element(screen.getByRole('treeitem', {name: /Task 149$/})).toBeInTheDocument();
		await expect.element(screen.getByRole('treeitem', {name: /Task 0$/})).not.toBeInTheDocument();

		await userEvent.hover(screen.getByRole('button', {name: 'Open other instance'}));
		await userEvent.click(screen.getByRole('button', {name: 'Open other instance'}));

		await expect.element(screen.getByRole('treeitem', {name: /Order process/})).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: /Task 149$/})).not.toBeInTheDocument();
	});

	it.for([
		{query: '?elementSearch=missing', heading: 'No matching elements'},
		{query: '?elementStatus=active', heading: 'No active elements'},
		{query: '?elementStatus=incidents', heading: 'No elements with incidents'},
	])('should announce empty results for "$heading"', async ({query, heading}, {worker}) => {
		const screen = await renderHistory(worker, {
			query,
			handlers: [
				mockQueryElementInstancesEndpoint({
					successResponse: HttpResponse.json(createQueryElementInstancesResponse([])),
				}),
			],
		});

		await expect.element(screen.getByText('0 matching elements')).toHaveAttribute('aria-live', 'polite');
		await expect.element(screen.getByText(heading)).toBeVisible();
	});

	it('should hide the search, sort, and display controls in modification mode', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			mockQueryBatchOperationItemsEndpoint({successResponse: HttpResponse.json(createQueryElementInstancesResponse())}),
			scopedElementInstances(instance.processInstanceKey, [leaf]),
		);
		const screen = await renderWithRouter(ModificationHarness, {
			path,
			initialEntry: `/operate/processes/${instance.processInstanceKey}/variables?elementSearch=nested&elementStatus=incidents`,
		});

		await expect.element(screen.getByRole('treeitem', {name: /Leaf task/})).toBeVisible();
		await expect.element(screen.getByText('1 matching element')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('searchbox', {name: 'Search instance history'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('switch', {name: 'End date'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Latest first'})).not.toBeInTheDocument();
	});
});
