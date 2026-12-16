/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockCancelProcessInstanceEndpoint,
	mockGetBatchOperationEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockResolveProcessInstanceIncidentsEndpoint,
	mockResumeProcessInstanceEndpoint,
	mockSuspendProcessInstanceEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createBatchOperation,
	createBatchOperationItem,
	createQueryBatchOperationItemsResponse,
} from '#/shared-test-modules/api-mocks/batch-operations';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {useState} from 'react';
import {userEvent} from 'vitest/browser';
import {Notifications} from '#/shared/notifications/components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {InstancesTable} from './InstancesTable';
import type {ProcessesSearch} from './processesFilter';

const BASE_SEARCH: ProcessesSearch = {
	active: true,
	incidents: true,
	completed: false,
	canceled: false,
	suspended: true,
};

function renderInstancesTable(search: ProcessesSearch = BASE_SEARCH, basepath = '') {
	return renderWithRouter(
		() => (
			// The table's scroll container is `height: 100%` and needs a sized ancestor, which the
			// full page's Frame/ResizablePanel normally provides — give it one here in isolation.
			<div style={{height: '100vh'}}>
				<InstancesTable search={search} />
				<Notifications />
			</div>
		),
		{path: '/operate/processes', basepath, initialEntry: `${basepath}/operate/processes`},
	);
}

// Renders the table with a button that swaps in a second search, so a filter or sort change can be
// driven the way the page drives it — by handing the component a new search — rather than remounting.
function renderSearchHarness(initial: ProcessesSearch, next: ProcessesSearch) {
	function Harness() {
		const [search, setSearch] = useState(initial);
		return (
			<div style={{height: '100vh'}}>
				<button type="button" onClick={() => setSearch(next)}>
					change search
				</button>
				<InstancesTable search={search} />
			</div>
		);
	}

	return renderWithRouter(Harness, {path: '/operate/processes'});
}

function getRowAction(
	screen: Pick<Awaited<ReturnType<typeof renderInstancesTable>>, 'getByRole'>,
	key: string,
	name: string,
) {
	return screen.getByRole('row', {name: new RegExp(`View instance ${key}\\b`)}).getByRole('button', {name});
}

const EMPTY_BATCH_OPERATION_ITEMS_RESPONSE = HttpResponse.json(createQueryBatchOperationItemsResponse({items: []}));

describe('<InstancesTable />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		vi.useRealTimers();
		sessionStorage.clear();
		notificationsStore.reset();
	});

	it('should render process instance rows', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order Process'}),
							createProcessInstance({processInstanceKey: '2', processDefinitionName: 'Payment Process'}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();
		const panel = screen.getByRole('region', {name: 'Process Instances Panel'});

		await expect.element(panel.getByText('Order Process')).toBeVisible();
		await expect.element(panel.getByText('Payment Process')).toBeVisible();
	});

	it('should keep the header and the operations column visible while scrolling a narrow table', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: Array.from({length: 20}, (_, index) =>
							createProcessInstance({processInstanceKey: String(index + 1), state: 'ACTIVE'}),
						),
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderWithRouter(
			() => (
				<div style={{height: '240px', width: '480px', display: 'flex', flexDirection: 'column'}}>
					<InstancesTable search={BASE_SEARCH} />
				</div>
			),
			{path: '/operate/processes'},
		);
		const operationsHeader = screen.getByRole('columnheader', {name: 'Operations'});
		const lastRow = screen.getByRole('row').last();

		await expect.element(operationsHeader).toBeInViewport({ratio: 1});
		await expect.element(lastRow).not.toBeInViewport();

		await userEvent.wheel(screen.getByRole('table'), {delta: {y: 2000}});

		await expect.element(lastRow).toBeInViewport();
		await expect.element(operationsHeader).toBeInViewport({ratio: 1});
		await expect.element(lastRow.getByRole('cell').last()).toBeInViewport({ratio: 1});
	});

	it('should show a loading table instead of the empty state while initially fetching', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse()),
				delay: 'infinite',
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(screen.getByText('There are no Instances matching this filter set')).not.toBeInTheDocument();
	});

	it('should link each instance key to its process instance page', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '42'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();

		await expect
			.element(screen.getByRole('link', {name: 'View instance 42'}))
			.toHaveAttribute('href', '/operate/processes/42');
	});

	it('should show the version tag and business ID columns only when a row has one', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('columnheader', {name: 'Sort by Name'})).toBeVisible();
		await expect.element(screen.getByRole('columnheader', {name: 'Version Tag'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('columnheader', {name: 'Sort by Business ID'})).not.toBeInTheDocument();
	});

	it('should show the version tag and business ID columns when a row has them', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({
								processInstanceKey: '1',
								processDefinitionVersionTag: 'v1.2',
								businessId: 'order-1',
							}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('v1.2')).toBeVisible();
		await expect.element(screen.getByText('order-1')).toBeVisible();
	});

	it('should render an incident icon for an instance with an incident', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE', hasIncident: true})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByTestId('INCIDENT-icon')).toBeVisible();
	});

	it('should show the empty message with a hint when no instance state is selected', async () => {
		const screen = await renderInstancesTable({
			active: false,
			incidents: false,
			completed: false,
			canceled: false,
			suspended: false,
		});

		await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
		await expect.element(screen.getByText('To see some results, select at least one Instance state')).toBeVisible();
	});

	it('should not show the "select a state" hint when suspended alone is selected and empty', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
		);

		const screen = await renderInstancesTable({
			active: false,
			incidents: false,
			completed: false,
			canceled: false,
			suspended: true,
		});

		await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
		await expect
			.element(screen.getByText('To see some results, select at least one Instance state'))
			.not.toBeInTheDocument();
	});

	it('should still render when a hand-edited URL carries an unparseable date', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order Process'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, startDateFrom: 'not-a-date'});

		await expect.element(screen.getByText('Order Process')).toBeVisible();
	});

	it('should clear stale rows when the last instance state filter is removed', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', processDefinitionName: 'Order Process'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderSearchHarness(BASE_SEARCH, {
			active: false,
			incidents: false,
			completed: false,
			canceled: false,
			suspended: false,
		});
		await expect.element(screen.getByText('Order Process')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'change search'}));

		await expect.element(screen.getByText('Order Process')).not.toBeInTheDocument();
		await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
	});

	it('should not show the operation state column outside a batch operation filter', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('link', {name: 'View instance 1'})).toBeVisible();
		await expect.element(screen.getByRole('columnheader', {name: 'Operation State'})).not.toBeInTheDocument();
	});

	it('should report each instance operation state when filtering by a batch operation', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'}), createProcessInstance({processInstanceKey: '2'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({processInstanceKey: '1', state: 'COMPLETED'}),
							createBatchOperationItem({processInstanceKey: '2', state: 'FAILED', errorMessage: 'boom'}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable({
			...BASE_SEARCH,
			active: false,
			incidents: false,
			suspended: false,
			completed: true,
			batchOperationKey: 'batch-op-1',
		});

		await expect.element(screen.getByRole('columnheader', {name: 'Operation State'})).toBeVisible();
		await expect.element(screen.getByText('COMPLETED')).toBeVisible();
		await expect.element(screen.getByText('FAILED')).toBeVisible();
		await expect.element(screen.getByText('boom')).not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('button', {name: 'Show failure details for instance 1'}))
			.not.toBeInTheDocument();
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 2'}));
		await expect.element(screen.getByText('boom')).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 2'}));
		await expect.element(screen.getByText('boom')).not.toBeInTheDocument();
	});

	it.for([null])('should show the fallback for a failed item with %s error message', async (errorMessage, {worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage})],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Operation failed')).toBeVisible();
	});

	it('should not show failure details for a failed item with an empty error message', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: ''})],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await expect.element(screen.getByText('FAILED')).toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: 'Show failure details for instance 1'}))
			.not.toBeInTheDocument();
	});

	it('should keep failure details attached to the instance across filter changes', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'First failed'})],
					}),
				),
			}),
		);
		const screen = await renderSearchHarness(
			{...BASE_SEARCH, batchOperationKey: 'batch-op-1'},
			{...BASE_SEARCH, batchOperationKey: 'batch-op-1', processInstanceKey: '2'},
		);
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('First failed')).toBeVisible();

		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '2'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({processInstanceKey: '2', state: 'FAILED', errorMessage: 'Second failed'}),
						],
					}),
				),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'change search'}));

		await expect.element(screen.getByText('First failed')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Show failure details for instance 2'})).toBeVisible();
		await expect.element(screen.getByText('Second failed')).not.toBeInTheDocument();
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 2'}));
		await expect.element(screen.getByText('Second failed')).toBeVisible();
	});

	it('should remove expanded failure details when the batch operation filter is cleared', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'First failed'})],
					}),
				),
			}),
		);
		const screen = await renderSearchHarness({...BASE_SEARCH, batchOperationKey: 'batch-op-1'}, BASE_SEARCH);
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('First failed')).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'change search'}));

		await expect.element(screen.getByText('First failed')).not.toBeInTheDocument();
		await expect
			.element(screen.getByRole('button', {name: 'Show failure details for instance 1'}))
			.not.toBeInTheDocument();
		await expect.element(screen.getByRole('columnheader', {name: 'Operation State'})).not.toBeInTheDocument();
	});

	it('should reset the expanded detail when the batch operation key changes for the same instance', async ({
		worker,
	}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Old failure'})],
					}),
				),
			}),
		);
		const screen = await renderSearchHarness(
			{...BASE_SEARCH, batchOperationKey: 'batch-op-1'},
			{...BASE_SEARCH, batchOperationKey: 'batch-op-2'},
		);
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Old failure')).toBeVisible();

		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'New failure'})],
					}),
				),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'change search'}));

		await expect.element(screen.getByText('Old failure')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Show failure details for instance 1'})).toBeVisible();
		await expect.element(screen.getByText('New failure')).not.toBeInTheDocument();
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('New failure')).toBeVisible();
	});

	it('should preserve expanded failure details when selecting an instance', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Failed'})],
					}),
				),
			}),
		);
		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Failed')).toBeVisible();

		let itemRequests = 0;
		worker.events.on('request:start', ({request}) => {
			if (request.url.endsWith('/batch-operation-items/search')) {
				itemRequests++;
			}
		});
		try {
			await userEvent.click(screen.getByRole('cell', {name: 'Select instance 1'}));
			await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).toBeChecked();
			await expect.element(screen.getByText('Failed')).toBeVisible();
			await expect
				.element(screen.getByRole('button', {name: 'Show failure details for instance 1'}))
				.toHaveAttribute('aria-expanded', 'true');
			expect(itemRequests).toBe(0);
		} finally {
			worker.events.removeAllListeners('request:start');
		}
	});

	it('should abort the old batch item request when the batch filter changes', async ({worker}) => {
		const originalFetch = globalThis.fetch;
		const itemRequests: {request: Request; body: Promise<unknown>}[] = [];
		const fetchSpy = vi.spyOn(globalThis, 'fetch').mockImplementation((input, init) => {
			if (input instanceof Request && input.url.endsWith('/batch-operation-items/search')) {
				itemRequests.push({request: input, body: input.clone().json()});
			}
			return originalFetch(input, init);
		});
		try {
			worker.use(
				mockQueryProcessInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
					),
				}),
				mockQueryBatchOperationItemsEndpoint({
					successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE,
					delay: 'infinite',
				}),
			);
			const screen = await renderSearchHarness(
				{...BASE_SEARCH, batchOperationKey: 'batch-op-1'},
				{...BASE_SEARCH, batchOperationKey: 'batch-op-2'},
			);
			let oldRequest: Request | undefined;
			await expect
				.poll(async () => {
					for (const {request, body} of itemRequests) {
						const payload = z
							.object({filter: z.object({batchOperationKey: z.object({$eq: z.literal('batch-op-1')})})})
							.safeParse(await body);
						if (payload.success) {
							oldRequest = request;
							return true;
						}
					}
					return false;
				})
				.toBe(true);

			worker.use(
				mockQueryBatchOperationItemsEndpoint({
					successResponse: HttpResponse.json(
						createQueryBatchOperationItemsResponse({
							items: [
								createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'New failure'}),
							],
						}),
					),
				}),
			);
			await userEvent.click(screen.getByRole('button', {name: 'change search'}));

			await expect.poll(() => oldRequest?.signal.aborted).toBe(true);
			await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
			await expect.element(screen.getByText('New failure')).toBeVisible();
		} finally {
			fetchSpy.mockRestore();
		}
	});

	it('should report all operation item states for the same process instance', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								itemKey: 'item-2',
								processInstanceKey: '1',
								state: 'FAILED',
								errorMessage: 'Incident failed',
							}),
							createBatchOperationItem({itemKey: 'item-1', processInstanceKey: '1', state: 'COMPLETED'}),
						],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await expect.element(screen.getByText('FAILED, COMPLETED')).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Incident failed')).toBeVisible();
	});

	it('should show every failed item message for one instance with a fallback for missing messages', async ({
		worker,
	}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								itemKey: 'item-1',
								processInstanceKey: '1',
								state: 'FAILED',
								errorMessage: 'Incident A failed',
							}),
							createBatchOperationItem({
								itemKey: 'item-2',
								processInstanceKey: '1',
								state: 'FAILED',
								errorMessage: 'Incident B failed',
							}),
							createBatchOperationItem({itemKey: 'item-3', processInstanceKey: '1', state: 'FAILED'}),
						],
					}),
				),
			}),
		);
		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));

		await expect
			.element(screen.getByRole('row').filter({hasText: 'Incident A failed'}))
			.toMatchTextContent(/Incident A failed\s+Incident B failed\s+Operation failed/);
	});

	it.for([1, 50, 10_000])(
		'should find a failed item beyond a page of %s operation items',
		async (pageSize, {worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
					),
				}),
				mockQueryBatchOperationItemsEndpoint({
					schema: z.object({page: z.object({after: z.undefined().optional(), limit: z.literal(10_000)})}),
					successResponse: HttpResponse.json(
						createQueryBatchOperationItemsResponse({
							items: Array.from({length: pageSize}, (_, index) =>
								createBatchOperationItem({itemKey: `item-${index}`, processInstanceKey: '1', state: 'COMPLETED'}),
							),
							page: {totalItems: pageSize + 1, endCursor: 'next-page'},
						}),
					),
					failureResponse: HttpResponse.json({}, {status: 500}),
					once: true,
				}),
				mockQueryBatchOperationItemsEndpoint({
					schema: z.object({page: z.object({after: z.literal('next-page'), limit: z.literal(10_000)})}),
					successResponse: HttpResponse.json(
						createQueryBatchOperationItemsResponse({
							items: [
								createBatchOperationItem({
									itemKey: `item-${pageSize}`,
									processInstanceKey: '1',
									state: 'FAILED',
									errorMessage: 'Late failure',
								}),
							],
							page: {totalItems: pageSize + 1},
						}),
					),
					failureResponse: HttpResponse.json({}, {status: 500}),
				}),
			);
			const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

			await expect.element(screen.getByText('FAILED, COMPLETED')).toBeVisible();
			await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
			await expect.element(screen.getByText('Late failure')).toBeVisible();
		},
	);

	it('should finish when the cursor ends even if the total count is only a lower bound', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({after: z.undefined().optional()})}),
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Failed'})],
						page: {totalItems: 1, hasMoreTotalItems: true, endCursor: 'last-page'},
					}),
				),
				failureResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						page: {totalItems: 1, hasMoreTotalItems: true, endCursor: null},
					}),
				),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Failed')).toBeVisible();
	});

	it('should not request another page when the reported total is exact', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				schema: z.object({page: z.object({after: z.undefined().optional()})}),
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: Array.from({length: 50}, (_, index) =>
							createBatchOperationItem({itemKey: `item-${index}`, processInstanceKey: '1', state: 'COMPLETED'}),
						),
						page: {totalItems: 50, endCursor: 'last-page'},
					}),
				),
				failureResponse: new HttpResponse(null, {status: 503}),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await expect.element(screen.getByText('COMPLETED')).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should refresh active operation item states until they finish', async ({worker}) => {
		vi.useFakeTimers({shouldAdvanceTime: true});
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});
		await expect.element(screen.getByText('ACTIVE')).toBeVisible();

		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'COMPLETED'})],
					}),
				),
			}),
		);
		await vi.advanceTimersByTimeAsync(5000);

		await expect.element(screen.getByText('COMPLETED')).toBeVisible();
	});

	it('should keep polling a suspended-only view, since a resume elsewhere can change it', async ({worker}) => {
		vi.useFakeTimers({shouldAdvanceTime: true});
		let searchRequests = 0;
		worker.events.on('request:start', ({request}) => {
			if (request.method === 'POST' && request.url.includes('/process-instances/search')) {
				searchRequests++;
			}
		});
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		await renderInstancesTable({
			...BASE_SEARCH,
			active: false,
			incidents: false,
			completed: false,
			canceled: false,
			suspended: true,
		});
		await expect.poll(() => searchRequests).toBe(1);

		await vi.advanceTimersByTimeAsync(5000);

		await expect.poll(() => searchRequests).toBe(2);
		worker.events.removeAllListeners('request:start');
	});

	it('should report an operation item request failure instead of an empty state', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json({}, {status: 403}),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('should hide cached failure details when the operation request fails and restore them on recovery', async ({
		worker,
	}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Initial failure'}),
						],
					}),
				),
			}),
		);
		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});
		await expect.element(screen.getByRole('button', {name: 'Show failure details for instance 1'})).toBeVisible();

		worker.use(mockQueryBatchOperationItemsEndpoint({successResponse: new HttpResponse(null, {status: 503})}));
		await screen.queryClient.invalidateQueries({queryKey: ['batchOperationItems', 'forInstances']});

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: 'Show failure details for instance 1'}))
			.not.toBeInTheDocument();

		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Recovered failure'}),
						],
					}),
				),
			}),
		);
		await screen.queryClient.invalidateQueries({queryKey: ['batchOperationItems', 'forInstances']});

		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Recovered failure')).toBeVisible();
	});

	it('should announce operation state loading once without assertive cell announcements', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'}), createProcessInstance({processInstanceKey: '2'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse()),
				delay: 'infinite',
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});
		await expect.element(screen.getByRole('columnheader', {name: 'Operation State'})).toBeVisible();

		expect(document.querySelectorAll('[aria-live="assertive"]')).toHaveLength(0);
		await expect.element(screen.getByText('Loading...')).toHaveAttribute('aria-live', 'polite');
	});

	it('should fall back to a placeholder for an instance with no matching operation item', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						// An end date keeps `--` unique to the operation-state cell.
						items: [
							createProcessInstance({
								processInstanceKey: '1',
								state: 'COMPLETED',
								endDate: '2026-01-15T11:00:00.000Z',
							}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});

		await expect.element(screen.getByRole('columnheader', {name: 'Operation State'})).toBeVisible();
		await expect.element(screen.getByText('--')).toBeVisible();
	});

	it('should link instances and parents within the deployment basepath', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({processInstanceKey: '1', parentProcessInstanceKey: '99'}),
							createProcessInstance({processInstanceKey: '2', parentProcessInstanceKey: null}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable(BASE_SEARCH, '/camunda');

		await expect
			.element(screen.getByRole('link', {name: 'View instance 1', exact: true}))
			.toHaveAttribute('href', '/camunda/operate/processes/1');
		await expect
			.element(screen.getByRole('link', {name: 'View parent instance 99'}))
			.toHaveAttribute('href', '/camunda/operate/processes/99');
		await expect.element(screen.getByText('None')).toBeVisible();
	});

	it('should offer retry and cancel for an active instance with an incident', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE', hasIncident: true})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('button', {name: /retry/i})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: /cancel/i})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: /delete/i})).not.toBeInTheDocument();
	});

	it('should offer suspend for an active instance, and resume for a suspended one', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'}),
							createProcessInstance({processInstanceKey: '2', state: 'SUSPENDED'}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(getRowAction(screen, '1', 'Suspend Instance')).toBeVisible();
		await expect.element(getRowAction(screen, '2', 'Resume Instance')).toBeVisible();
		await expect.element(getRowAction(screen, '1', 'Resume Instance')).not.toBeInTheDocument();
		await expect.element(getRowAction(screen, '2', 'Suspend Instance')).not.toBeInTheDocument();
	});

	it('should wait for a suspend command to take effect before clearing the spinner', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
			}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})),
			}),
		);

		const screen = await renderInstancesTable();
		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));

		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})),
			}),
		);

		await expect.element(screen.getByTestId('operation-spinner')).not.toBeInTheDocument();
	});

	it('should preserve an in-flight row action when its batch item becomes failed', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
				delay: 'infinite',
			}),
		);
		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});
		await expect.element(screen.getByRole('columnheader', {name: 'Operation State'})).toBeVisible();
		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));
		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();

		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Failed'})],
					}),
				),
			}),
		);
		await screen.queryClient.invalidateQueries({queryKey: ['batchOperationItems', 'forInstances']});

		await expect.element(screen.getByRole('button', {name: 'Show failure details for instance 1'})).toBeVisible();
		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();
		await expect.element(getRowAction(screen, '1', 'Suspend Instance')).toBeDisabled();
	});

	it('should keep an expanded failure visible while a row action is in flight', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1'})]}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'Before'})],
					}),
				),
			}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
				delay: 'infinite',
			}),
		);
		const screen = await renderInstancesTable({...BASE_SEARCH, batchOperationKey: 'batch-op-1'});
		await userEvent.click(screen.getByRole('button', {name: 'Show failure details for instance 1'}));
		await expect.element(screen.getByText('Before')).toBeVisible();

		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));
		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();

		worker.use(
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [createBatchOperationItem({processInstanceKey: '1', state: 'FAILED', errorMessage: 'After'})],
					}),
				),
			}),
		);
		await screen.queryClient.invalidateQueries({queryKey: ['batchOperationItems', 'forInstances']});

		await expect.element(screen.getByText('After')).toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: 'Show failure details for instance 1'}))
			.toHaveAttribute('aria-expanded', 'true');
		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();
		await expect.element(getRowAction(screen, '1', 'Suspend Instance')).toBeDisabled();
	});

	it('should wait for a resume command to take effect before clearing the spinner', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockResumeProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
			}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})),
			}),
		);

		const screen = await renderInstancesTable();
		await userEvent.hover(screen.getByRole('columnheader', {name: /^(Sort by )?Name$/}));
		await userEvent.click(getRowAction(screen, '1', 'Resume Instance'));

		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})),
			}),
		);

		await expect.element(screen.getByTestId('operation-spinner')).not.toBeInTheDocument();
	});

	it.for([
		{action: 'Suspend Instance', state: 'ACTIVE', nextState: 'SUSPENDED', notification: 'Instance suspended'},
		{action: 'Resume Instance', state: 'SUSPENDED', nextState: 'ACTIVE', notification: 'Instance resumed'},
	] as const)(
		'should show "$notification" once $action takes effect',
		async ({action, state, nextState, notification}, {worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryProcessInstancesResponse({items: [createProcessInstance({processInstanceKey: '1', state})]}),
					),
				}),
				mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
				mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
				mockResumeProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
				mockGetProcessInstanceEndpoint({
					successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: nextState})),
				}),
			);

			const screen = await renderInstancesTable();
			await userEvent.click(getRowAction(screen, '1', action));

			await expect.element(screen.getByText(notification)).toBeVisible();
		},
	);

	it('should notify the user when a suspend fails', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 500, statusText: 'Internal Server Error'}),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));

		await expect.element(screen.getByText('Failed to suspend process instance')).toBeVisible();
		await expect.element(screen.getByText('Internal Server Error')).toBeVisible();
	});

	it('should show the API problem detail when a suspend is rejected with a 409', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: HttpResponse.json(
					createProblemDetails({status: 409, detail: 'Instance is in an invalid state for this command'}),
					{status: 409},
				),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));

		await expect.element(screen.getByText('Failed to suspend process instance')).toBeVisible();
		await expect.element(screen.getByText('Instance is in an invalid state for this command')).toBeVisible();
	});

	it.for([
		{
			name: 'the API problem detail',
			response: HttpResponse.json(createProblemDetails({status: 403, detail: 'Cancel is not allowed here'}), {
				status: 403,
			}),
			subtitle: 'Cancel is not allowed here',
		},
		{
			name: 'Forbidden when the body and status text are blank',
			response: new HttpResponse(null, {status: 403, statusText: ' '}),
			subtitle: 'Forbidden',
		},
	])('should show $name when a cancel is rejected with a 403', async ({response, subtitle}, {worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockGetProcessInstanceCallHierarchyEndpoint({successResponse: HttpResponse.json([])}),
			mockCancelProcessInstanceEndpoint({successResponse: response}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(screen.getByRole('button', {name: /cancel/i}));
		await userEvent.click(screen.getByRole('button', {name: 'Apply', exact: true}));

		await expect.element(screen.getByText('Failed to cancel process instance')).toBeVisible();
		await expect.element(screen.getByText(subtitle, {exact: true})).toBeVisible();
	});

	it('should notify the user when a resume fails', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockResumeProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 500, statusText: 'Internal Server Error'}),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(getRowAction(screen, '1', 'Resume Instance'));

		await expect.element(screen.getByText('Failed to resume process instance')).toBeVisible();
		await expect.element(screen.getByText('Internal Server Error')).toBeVisible();
	});

	it('should warn the user when suspend is forbidden', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 403}),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		expect(document.querySelector('.cds--toast-notification--warning')).not.toBeNull();
	});

	it('should warn the user when resume is forbidden', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockResumeProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 403}),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(getRowAction(screen, '1', 'Resume Instance'));

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		expect(document.querySelector('.cds--toast-notification--warning')).not.toBeNull();
	});

	it('should fail instead of spinning forever if the target state is never observed', async ({worker}) => {
		vi.useFakeTimers({shouldAdvanceTime: true});
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockSuspendProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
			}),
			// The command was accepted, but the instance keeps reporting ACTIVE — e.g. it was
			// canceled elsewhere while the suspend was in flight, so SUSPENDED is never observed.
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'ACTIVE'})),
			}),
		);

		const screen = await renderInstancesTable();
		await userEvent.click(getRowAction(screen, '1', 'Suspend Instance'));

		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();

		// Each retry's fetch resolves through MSW in real time, which fake timers cannot advance.
		// Advancing on every poll attempt keeps stepping the clock until all 30 retries have run,
		// however long the fetches take, instead of assuming each finished within a fixed step.
		await expect
			.poll(
				async () => {
					await vi.advanceTimersByTimeAsync(1000);
					return screen.getByText('Failed to suspend process instance').elements().length;
				},
				{timeout: 30_000},
			)
			.toBeGreaterThan(0);
		await expect.element(screen.getByTestId('operation-spinner')).not.toBeInTheDocument();
	}, 40_000);

	it('should disable an action and show a spinner while that operation is active', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE', hasIncident: true})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(
					createQueryBatchOperationItemsResponse({
						items: [
							createBatchOperationItem({
								processInstanceKey: '1',
								state: 'ACTIVE',
								operationType: 'RESOLVE_INCIDENT',
							}),
						],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('button', {name: /retry/i})).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: /cancel/i})).not.toBeDisabled();
		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();
	});

	it('should offer cancel for a suspended instance', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByRole('button', {name: /cancel/i})).toBeVisible();
	});

	it('should wait for a suspended instance cancellation to finish', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockGetProcessInstanceCallHierarchyEndpoint({
				successResponse: HttpResponse.json([]),
			}),
			mockCancelProcessInstanceEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
			}),
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'SUSPENDED'})),
			}),
		);

		const screen = await renderInstancesTable();
		await userEvent.click(screen.getByRole('button', {name: /cancel/i}));
		await userEvent.click(screen.getByRole('button', {name: 'Apply', exact: true}));

		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({processInstanceKey: '1', state: 'TERMINATED'})),
			}),
		);

		await expect.element(screen.getByTestId('operation-spinner')).not.toBeInTheDocument();
	});

	it('should offer only delete for a finished instance', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({
								processInstanceKey: '1',
								state: 'COMPLETED',
								endDate: '2026-01-15T11:00:00.000Z',
							}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
		);

		const screen = await renderInstancesTable({...BASE_SEARCH, completed: true});

		await expect.element(screen.getByRole('button', {name: /delete/i})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: /cancel/i})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: /suspend/i})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: /resume/i})).not.toBeInTheDocument();
	});

	it('should wait for incident retry to finish before refreshing the row', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({
								processInstanceKey: '1',
								processDefinitionName: 'Incident Process',
								state: 'ACTIVE',
								hasIncident: true,
							}),
						],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json({batchOperationKey: 'batch-op-1'}),
			}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: 'batch-op-1', state: 'ACTIVE'})),
			}),
		);

		const screen = await renderInstancesTable();
		await userEvent.click(screen.getByRole('button', {name: /retry/i}));

		await expect.element(screen.getByTestId('operation-spinner')).toBeVisible();
		await expect.element(screen.getByText('Incident Process')).toBeVisible();

		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [
							createProcessInstance({
								processInstanceKey: '1',
								processDefinitionName: 'Recovered Process',
								state: 'ACTIVE',
								hasIncident: false,
							}),
						],
					}),
				),
			}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: 'batch-op-1', state: 'COMPLETED'})),
			}),
		);

		await expect.element(screen.getByText('Recovered Process')).toBeVisible();
		await expect.element(screen.getByTestId('operation-spinner')).not.toBeInTheDocument();
	});

	it('should notify the user when an operation fails', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE', hasIncident: true})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: new HttpResponse(null, {status: 500, statusText: 'Internal Server Error'}),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(screen.getByRole('button', {name: /retry/i}));

		await expect.element(screen.getByText('Failed to retry incidents')).toBeVisible();
		await expect.element(screen.getByText('Internal Server Error')).toBeVisible();
	});

	it('should warn the user when incident retry is forbidden', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1', state: 'ACTIVE', hasIncident: true})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json(createQueryBatchOperationItemsResponse({items: []})),
			}),
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: new HttpResponse(null, {status: 403}),
			}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(screen.getByRole('button', {name: /retry/i}));

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		expect(document.querySelector('.cds--toast-notification--warning')).not.toBeNull();
	});

	it('should select all again with one click after every row was deselected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '1'}), createProcessInstance({processInstanceKey: '2'})],
					}),
				),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);

		const screen = await renderInstancesTable();

		await userEvent.click(screen.getByRole('checkbox', {name: 'Select all items'}), {force: true});
		await expect.element(screen.getByRole('checkbox', {name: 'Select all items'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).toBeChecked();

		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance 1'}), {force: true});
		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance 2'}), {force: true});
		await expect.element(screen.getByRole('checkbox', {name: 'Select all items'})).not.toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).not.toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).not.toBeChecked();

		await userEvent.click(screen.getByRole('checkbox', {name: 'Select all items'}), {force: true});

		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 1'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance 2'})).toBeChecked();
	});

	it('should keep remaining selections in an exact refresh window', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval']});
		const items = [
			createProcessInstance({processInstanceKey: 'A'}),
			createProcessInstance({processInstanceKey: 'B'}),
			createProcessInstance({processInstanceKey: 'C'}),
		];
		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items})),
			}),
			mockQueryBatchOperationItemsEndpoint({successResponse: EMPTY_BATCH_OPERATION_ITEMS_RESPONSE}),
		);
		const screen = await renderInstancesTable();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance C'})).toBeVisible();
		await userEvent.click(screen.getByRole('checkbox', {name: 'Select all items'}), {force: true});
		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance A'}), {force: true});

		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: items.slice(1)})),
			}),
		);
		await vi.advanceTimersByTimeAsync(5000);
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance A'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('checkbox', {name: 'Select all items'})).toBeChecked();
		await userEvent.click(screen.getByRole('checkbox', {name: 'Select instance B'}), {force: true});

		await expect.element(screen.getByRole('checkbox', {name: 'Select all items'})).toBePartiallyChecked();
		await expect.element(screen.getByText('1 item selected')).toBeVisible();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance B'})).not.toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Select instance C'})).toBeChecked();
	});
});
