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
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockQueryBatchOperationItemsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import type {QueryProcessInstancesResponseBody} from '@camunda/camunda-api-zod-schemas/8.11';
import type {ProcessesSearch} from '../processesFilter';
import {InstancesTable} from './InstancesTable';

const BASE_SEARCH: ProcessesSearch = {
	active: true,
	incidents: true,
	suspended: true,
	completed: false,
	canceled: false,
};
const PATH = '/operate-preview/processes';

function renderInstancesTable(search: ProcessesSearch = BASE_SEARCH) {
	return renderWithRouter(
		() => (
			<div style={{height: '100vh'}}>
				<InstancesTable search={search} processDefinitionSelection={{kind: 'no-match'}} onMigrationEnter={vi.fn()} />
			</div>
		),
		{path: PATH, initialEntry: PATH},
	);
}

function mockInstances(
	items: ReturnType<typeof createProcessInstance>[],
	page?: Partial<QueryProcessInstancesResponseBody['page']>,
) {
	return mockQueryProcessInstancesEndpoint({
		successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items, page})),
	});
}

describe('<InstancesTable /> (design system)', () => {
	it.beforeEach(({worker}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json({items: [], page: {totalItems: 0}}),
			}),
		);
	});

	afterEach(() => {
		vi.useRealTimers();
		sessionStorage.clear();
	});

	it('should render process instance rows with the instance and parent links', async ({worker}) => {
		worker.use(
			mockInstances([
				createProcessInstance({
					processInstanceKey: '2251799813685249',
					processDefinitionName: 'Order process',
					parentProcessInstanceKey: '2251799813685000',
				}),
			]),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('table', {name: 'Process instances'})).toBeVisible();
		await expect.element(screen.getByText('Order process')).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: /View instance 2251799813685249/}))
			.toHaveAttribute('href', expect.stringMatching(/\/processes\/2251799813685249$/));
		await expect
			.element(screen.getByRole('link', {name: /View parent instance 2251799813685000/}))
			.toHaveAttribute('href', expect.stringMatching(/\/processes\/2251799813685000$/));
	});

	it('should expose the instance state as text for screen readers', async ({worker}) => {
		worker.use(
			mockInstances([
				createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order process', state: 'ACTIVE'}),
				createProcessInstance({
					processInstanceKey: '2',
					processDefinitionName: 'Shipping process',
					state: 'ACTIVE',
					hasIncident: true,
				}),
			]),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('row', {name: /Order process/}).getByText('Active')).toBeInTheDocument();
		await expect
			.element(screen.getByRole('row', {name: /Shipping process/}).getByText('Incidents'))
			.toBeInTheDocument();
	});

	it('should show the business ID column only when at least one row has one', async ({worker}) => {
		worker.use(mockInstances([createProcessInstance({processInstanceKey: '1', businessId: 'order-1'})]));

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('order-1')).toBeVisible();
	});

	it('should not show the business ID column when no row has one', async ({worker}) => {
		worker.use(mockInstances([createProcessInstance({processInstanceKey: '1', businessId: undefined})]));

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('button', {name: 'Start date'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Business ID'})).not.toBeInTheDocument();
	});

	it('should show the operation state column when filtered by a batch operation', async ({worker}) => {
		worker.use(
			mockInstances([createProcessInstance({processInstanceKey: '1'})]),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json({
					items: [
						{
							batchOperationKey: 'batch-1',
							itemKey: '1',
							processInstanceKey: '1',
							processDefinitionKey: '10',
							state: 'COMPLETED',
							operationType: 'CANCEL_PROCESS_INSTANCE',
							errorMessage: null,
						},
					],
					page: {totalItems: 1},
				}),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-1'});

		await expect.element(screen.getByRole('cell', {name: 'Operation state'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'COMPLETED'})).toBeVisible();
	});

	it('should show every row with an active operation, even when one row has several items', async ({worker}) => {
		const activeItem = (itemKey: string, processInstanceKey: string, operationType: string) => ({
			batchOperationKey: 'batch-1',
			itemKey,
			processInstanceKey,
			processDefinitionKey: '10',
			state: 'ACTIVE',
			operationType,
			errorMessage: null,
		});
		worker.use(
			mockInstances([
				createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order process'}),
				createProcessInstance({processInstanceKey: '2', processDefinitionName: 'Shipping process'}),
			]),
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({after: z.literal('cursor-1')})}),
				successResponse: HttpResponse.json({
					items: [activeItem('c', '2', 'CANCEL_PROCESS_INSTANCE')],
					page: {totalItems: 3, hasMoreTotalItems: false, endCursor: null},
				}),
				failureResponse: HttpResponse.json({
					items: [activeItem('a', '1', 'CANCEL_PROCESS_INSTANCE'), activeItem('b', '1', 'SUSPEND_PROCESS_INSTANCE')],
					page: {totalItems: 3, hasMoreTotalItems: true, endCursor: 'cursor-1'},
				}),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('row', {name: /Shipping process/}).getByRole('status')).toBeVisible();
	});

	it('should announce the operation state loading once', async ({worker}) => {
		worker.use(
			mockInstances([
				createProcessInstance({processInstanceKey: '1'}),
				createProcessInstance({processInstanceKey: '2'}),
			]),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json({items: [], page: {totalItems: 0}}),
				delay: 'infinite',
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-1'});

		await expect.element(screen.getByRole('status').first()).toHaveTextContent('Loading operation states');
	});

	it('should show the empty message with a hint when no state filter is selected', async ({worker}) => {
		worker.use(mockInstances([]));

		const screen = await renderInstancesTable({...BASE_SEARCH, active: false, incidents: false, suspended: false});

		await expect.element(screen.getByText('Select an instance state')).toBeVisible();
		await expect.element(screen.getByText('To see results, select at least one instance state')).toBeVisible();
	});

	it('should not show the empty message while the first page is loading', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
				delay: 'infinite',
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('region', {name: 'Process instances panel'})).toBeVisible();
		await expect.element(screen.getByText('No running instances yet')).not.toBeInTheDocument();
	});

	it('should show the error message when the search fails', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']}).setTimerTickMode('nextTimerAsync');
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: new HttpResponse(null, {status: 500}),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('should show a permission state when the search is forbidden', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json({}, {status: 403}),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('You need permission')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Try again'})).toBeVisible();
	});

	it('should show the instances after trying again', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']}).setTimerTickMode('nextTimerAsync');
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: new HttpResponse(null, {status: 500}),
			}),
		);
		const screen = await renderInstancesTable();
		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();

		worker.use(
			mockInstances([createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order process'})]),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByText('Order process')).toBeVisible();
	});

	it('should replace the loaded rows with the error state when a refresh fails', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
		worker.use(
			mockInstances([createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order process'})]),
		);
		const screen = await renderInstancesTable();
		await expect.element(screen.getByText('Order process')).toBeVisible();

		worker.use(mockQueryProcessInstancesEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
		await vi.advanceTimersByTimeAsync(5000);
		await vi.advanceTimersByTimeAsync(7000);

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect.element(screen.getByText('Order process')).not.toBeInTheDocument();
	});

	it('should select a row and reflect it in the selection count', async ({worker}) => {
		worker.use(mockInstances([createProcessInstance({processInstanceKey: '1'})]));

		const screen = await renderInstancesTable();

		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance 1'}));

		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).toBeChecked();
	});

	it('should select all again with one click after every row was deselected', async ({worker}) => {
		worker.use(
			mockInstances([
				createProcessInstance({processInstanceKey: '1'}),
				createProcessInstance({processInstanceKey: '2'}),
			]),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).toBeVisible();
		await userEvent.click(screen.getByRole('checkbox', {name: 'Select all instances'}));
		await expect.element(screen.getByRole('checkbox', {name: 'Select all instances'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).toBeChecked();

		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance 1'}));
		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance 2'}));
		await expect.element(screen.getByRole('checkbox', {name: 'Select all instances'})).not.toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).not.toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).not.toBeChecked();

		await userEvent.click(screen.getByRole('checkbox', {name: 'Select all instances'}));

		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).toBeChecked();
	});

	it.for([
		{
			name: 'exact',
			refreshPage: undefined,
			expectedHeader: 'true',
			expectedSelectedLabel: '1 instance selected',
		},
		{
			name: 'capped',
			refreshPage: {totalItems: 2, hasMoreTotalItems: true},
			expectedHeader: 'mixed',
			expectedSelectedLabel: '1+ instance selected',
		},
	])(
		'should keep remaining selections and one-click select all in a $name refresh window',
		async ({refreshPage, expectedHeader, expectedSelectedLabel}, {worker}) => {
			vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
			worker.use(
				mockInstances([
					createProcessInstance({processInstanceKey: 'A'}),
					createProcessInstance({processInstanceKey: 'B'}),
					createProcessInstance({processInstanceKey: 'C'}),
				]),
			);
			const screen = await renderInstancesTable();
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance C'})).toBeVisible();
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all instances'}));
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance A'}));

			worker.use(
				mockInstances(
					[createProcessInstance({processInstanceKey: 'B'}), createProcessInstance({processInstanceKey: 'C'})],
					refreshPage,
				),
			);
			await vi.advanceTimersByTimeAsync(5000);
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance A'})).not.toBeInTheDocument();
			await expect
				.element(screen.getByRole('checkbox', {name: 'Select all instances'}))
				.toHaveAttribute('aria-checked', expectedHeader);

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance B'}));

			await expect.element(screen.getByRole('checkbox', {name: 'Select all instances'})).toBePartiallyChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance B'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance C'})).toBeChecked();
			await expect.element(screen.getByText(expectedSelectedLabel, {exact: false})).toBeVisible();
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all instances'}));
			await expect.element(screen.getByRole('checkbox', {name: 'Select all instances'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance B'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance C'})).toBeChecked();
		},
	);

	it('should clear the selection when a refresh leaves only a partial page of excluded rows', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
		const instance = createProcessInstance({processInstanceKey: 'B'});
		worker.use(mockInstances([createProcessInstance({processInstanceKey: 'A'}), instance]));
		const screen = await renderInstancesTable();
		const header = screen.getByRole('checkbox', {name: 'Select all instances'});
		const firstRow = screen.getByRole('checkbox', {name: 'Select instance A'});
		const secondRow = screen.getByRole('checkbox', {name: 'Select instance B'});
		await expect.element(secondRow).toBeVisible();
		await userEvent.click(header);
		await userEvent.click(firstRow);
		await userEvent.click(secondRow);
		await expect.element(header).toHaveAttribute('aria-checked', 'false');

		worker.use(mockInstances([instance], {totalItems: 2, hasMoreTotalItems: false}));
		await vi.advanceTimersByTimeAsync(5000);
		await expect.element(firstRow).not.toBeInTheDocument();
		await expect.element(header).toBePartiallyChecked();
		await expect.element(secondRow).not.toBeChecked();

		await userEvent.click(header);
		await expect.element(header).toHaveAttribute('aria-checked', 'false');
		await expect.element(secondRow).not.toBeChecked();

		await userEvent.click(header);
		await expect.element(header).toBeChecked();
		await expect.element(secondRow).toBeChecked();
	});
});
