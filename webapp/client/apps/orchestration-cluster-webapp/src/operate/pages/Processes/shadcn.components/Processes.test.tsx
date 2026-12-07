/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Suspense} from 'react';
import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {useSearch} from '@tanstack/react-router';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockCurrentUserEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {
	createGetProcessDefinitionStatisticsResponse,
	createProcessDefinitionStatistic,
} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {setVariableConditions} from '../VariablesFilter/variableFilterStore';
import {processesSearchSchema} from '../processesFilter';
import {Processes} from './Processes';

const PATH = '/operate/processes';

const Harness = () => {
	const search = processesSearchSchema.parse(useSearch({strict: false}));
	return (
		<div style={{height: '100vh'}}>
			<Suspense fallback={null}>
				<Processes search={search} />
			</Suspense>
		</div>
	);
};

const BPMN_XML = `<?xml version="1.0" encoding="UTF-8"?>
<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" id="d" targetNamespace="http://bpmn.io/schema/bpmn">
  <bpmn:process id="order" isExecutable="true">
    <bpmn:startEvent id="start" name="Start" />
  </bpmn:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_1">
    <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="order">
      <bpmndi:BPMNShape id="start_di" bpmnElement="start">
        <dc:Bounds x="152" y="82" width="36" height="36" />
      </bpmndi:BPMNShape>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn:definitions>`;

const ORDER_V2 = createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 2});

describe('<Processes /> (design system)', () => {
	it.beforeEach(({worker}) => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		worker.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items: [ORDER_V2]})),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json({items: [], page: {totalItems: 0}}),
			}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);
	});

	afterEach(() => {
		vi.useRealTimers();
		sessionStorage.clear();
	});

	it('should render the sr-only processes title, the diagram panel, and the instances table', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await expect.element(screen.getByRole('heading', {name: 'Processes'})).toBeInTheDocument();
		await expect.element(screen.getByRole('region', {name: 'Diagram panel'})).toBeVisible();
		await expect.element(screen.getByText('Select a process', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Process instances panel'})).toBeVisible();
	});

	it('should write the selected process to the URL', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Order'}));

		await expect.poll(() => screen.router.state.location.search).toMatchObject({process: 'order', version: 2});
	});

	it('should select the only version when a single-version process is opened without a version', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?process=order`});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('2');
	});

	it('should keep all versions selected when a process with several versions is opened without a version', async ({
		worker,
	}) => {
		worker.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [ORDER_V2, createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 1})],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?process=order`});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('All versions');
	});

	it('should label a version as deleted when all its definitions are deleted', async ({worker}) => {
		worker.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							ORDER_V2,
							createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 1, state: 'DELETED'}),
						],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?process=order&version=1`});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('1 (Deleted)');
		await userEvent.click(screen.getByLabelText('Version'));
		await expect.element(screen.getByRole('option', {name: '1 (Deleted)', exact: true})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '2', exact: true})).toBeVisible();
	});

	it('should show only the Running states as checked by default', async () => {
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?active=true&incidents=true&suspended=true`,
		});

		await expect.element(screen.getByRole('checkbox', {name: 'Running instances'})).toBeChecked();
		await expect.element(screen.getByRole('checkbox', {name: 'Finished instances'})).not.toBeChecked();
	});

	it('should check both finished states when Finished instances is checked', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByRole('checkbox', {name: 'Finished instances'}));

		await expect.poll(() => screen.router.state.location.search).toMatchObject({completed: true, canceled: true});
	});

	it('should add an optional filter from the menu and serialize it to the URL', async () => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Error message'}));
		await userEvent.fill(screen.getByLabelText('Error message'), 'timeout');
		await vi.advanceTimersByTimeAsync(750);

		await expect.poll(() => screen.router.state.location.search).toMatchObject({errorMessage: 'timeout'});
	});

	it('should hide manually added optional filters when the header requests it', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});
		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Error message'}));
		await expect.element(screen.getByLabelText('Error message')).toBeVisible();

		await screen.router.navigate({
			to: PATH,
			search: {active: true, incidents: true},
			state: (state) => ({...state, operateHideOptionalFilters: true}),
		});

		await expect.element(screen.getByLabelText('Error message')).not.toBeInTheDocument();
	});

	it('should keep malformed date bounds on mount and drop them when another filter is submitted', async () => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?startDateFrom=not-a-date`,
		});

		await expect.poll(() => screen.router.state.location.search).toHaveProperty('startDateFrom', 'not-a-date');
		await vi.advanceTimersByTimeAsync(1000);
		await expect.poll(() => screen.router.state.location.search).toHaveProperty('startDateFrom', 'not-a-date');

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Error message'}));
		await userEvent.fill(screen.getByLabelText('Error message'), 'timeout');
		await vi.advanceTimersByTimeAsync(750);

		await expect.poll(() => screen.router.state.location.search).toMatchObject({errorMessage: 'timeout'});
		await expect.poll(() => screen.router.state.location.search).not.toHaveProperty('startDateFrom');
	});

	it.for([
		{name: 'Start date range', field: 'startDate', otherField: 'endDate'},
		{name: 'End date range', field: 'endDate', otherField: 'startDate'},
	])(
		'should apply the $name picked from a quick range to the $field filter',
		async ({name, field, otherField}, {worker}) => {
			const screen = await renderWithRouter(Harness, {
				path: PATH,
				initialEntry: `${PATH}?process=order&version=2&active=true`,
			});
			worker.use(
				mockQueryProcessInstancesEndpoint({
					schema: z.object({
						filter: z.object({
							[field]: z.strictObject({$gt: z.string(), $lt: z.string()}),
							[otherField]: z.never().optional(),
						}),
					}),
					successResponse: HttpResponse.json(
						createQueryProcessInstancesResponse({
							items: [createProcessInstance({processInstanceKey: '2251799813685251'})],
						}),
					),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
			);

			await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
			await userEvent.click(screen.getByRole('menuitem', {name}));
			await userEvent.click(screen.getByRole('button', {name: new RegExp(`^${name}`)}));
			await userEvent.click(screen.getByRole('button', {name: 'Last 24 hours'}));
			await userEvent.click(screen.getByRole('button', {name: 'Apply'}));

			await expect
				.element(screen.getByRole('button', {name: new RegExp(`^${name}`)}))
				.toMatchTextContent(/[A-Z][a-z]{2}\s\d{1,2},\s\d{4}.*[A-Z][a-z]{2}\s\d{1,2},\s\d{4}/);
			await expect.element(screen.getByRole('link', {name: /View instance 2251799813685251/})).toBeVisible();
		},
	);

	it('should reset all filters', async () => {
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?process=order&version=1&completed=true`,
		});

		await userEvent.click(screen.getByRole('button', {name: 'Reset filters'}));

		await expect
			.poll(() => screen.router.state.location.search)
			.toEqual({active: true, suspended: true, incidents: true});
	});

	it('should show the selected process name when the same process exists in two tenants', async ({worker}) => {
		sessionStorage.setItem(
			'clientConfig',
			JSON.stringify(
				createSystemConfiguration({
					deployment: {...createSystemConfiguration().deployment, isMultiTenancyEnabled: true},
				}),
			),
		);
		worker.use(
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(
					createCurrentUser({
						tenants: [
							{tenantId: 'tenant-a', name: 'Tenant A', description: null},
							{tenantId: 'tenant-b', name: 'Tenant B', description: null},
						],
					}),
				),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 2, tenantId: 'tenant-a'}),
							createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 2, tenantId: 'tenant-b'}),
						],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?tenantId=all&process=order&version=2`,
		});

		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Order');
	});

	it('should keep all versions selected for a process that exists in two tenants', async ({worker}) => {
		sessionStorage.setItem(
			'clientConfig',
			JSON.stringify(
				createSystemConfiguration({
					deployment: {...createSystemConfiguration().deployment, isMultiTenancyEnabled: true},
				}),
			),
		);
		worker.use(
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(
					createCurrentUser({
						tenants: [
							{tenantId: 'tenant-a', name: 'Tenant A', description: null},
							{tenantId: 'tenant-b', name: 'Tenant B', description: null},
						],
					}),
				),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 2, tenantId: 'tenant-a'}),
							createProcessDefinition({processDefinitionId: 'order', name: 'Order', version: 2, tenantId: 'tenant-b'}),
						],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?tenantId=all&process=order`,
		});

		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('All versions');
	});

	it('should keep the selected version when navigating back to a single-version process', async ({worker}) => {
		worker.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [ORDER_V2, createProcessDefinition({processDefinitionId: 'invoice', name: 'Invoice', version: 1})],
					}),
				),
			}),
		);
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?process=order`});
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('2');

		await userEvent.click(screen.getByLabelText('Name'));
		await userEvent.click(screen.getByRole('option', {name: 'Invoice'}));
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('1');
		screen.router.history.back();

		await expect.element(screen.getByLabelText('Name')).toHaveTextContent('Order');
		await expect.element(screen.getByLabelText('Version')).toHaveTextContent('2');
	});

	it('should keep showing an element filter that is absent from the loaded diagram', async () => {
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?process=order&elementId=removedTask`,
		});

		await expect.element(screen.getByLabelText('Element')).toHaveTextContent('removedTask');
	});

	it('should select and clear a diagram element in the URL, filter instances by it and restore it through history', async ({
		worker,
	}) => {
		worker.use(
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createGetProcessDefinitionStatisticsResponse([
						createProcessDefinitionStatistic({elementId: 'start', active: 1}),
					]),
				),
			}),
		);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?process=order&version=2&active=true`,
		});
		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();
		const startNode = screen.getByRole('button', {name: 'Start (start event)'});

		worker.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({filter: z.object({elementId: z.strictObject({$eq: z.literal('start')})})}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '2251799813685249'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		await userEvent.click(startNode);

		await expect.poll(() => screen.router.state.location.search).toMatchObject({elementId: 'start'});
		await expect.element(screen.getByRole('link', {name: /View instance 2251799813685249/})).toBeVisible();

		worker.use(
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
			}),
		);
		await userEvent.click(startNode);

		await expect.poll(() => screen.router.state.location.search).not.toHaveProperty('elementId');

		screen.router.history.back();

		await expect.poll(() => screen.router.state.location.search).toMatchObject({elementId: 'start'});
		await expect.element(screen.getByLabelText('Element')).toHaveTextContent('Start');
	});

	it('should move focus to the date range group when it is added from the menu', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Start date range'}));

		await expect.element(screen.getByRole('group', {name: 'Start date range'})).toHaveFocus();
	});

	it('should keep an unrelated invalid draft when an active optional filter is removed', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?errorMessage=timeout`});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Process instance key(s)'}));
		await userEvent.fill(screen.getByLabelText('Process instance key(s)'), 'abc');
		await userEvent.click(screen.getByRole('button', {name: 'Remove filter: Error message'}));

		await expect.poll(() => screen.router.state.location.search).not.toHaveProperty('errorMessage');
		await expect.element(screen.getByLabelText('Process instance key(s)')).toHaveValue('abc');
	});

	it('should discard an invalid draft when the filters are reset', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?errorMessage=timeout`});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Process instance key(s)'}));
		await userEvent.fill(screen.getByLabelText('Process instance key(s)'), 'abc');
		await userEvent.click(screen.getByRole('button', {name: 'Remove filter: Error message'}));
		await userEvent.click(screen.getByRole('button', {name: 'Reset filters'}));

		await expect.element(screen.getByRole('button', {name: 'More filters'})).toBeVisible();
		await expect.element(screen.getByLabelText('Process instance key(s)')).not.toBeInTheDocument();
	});

	it('should discard an invalid draft when the filters are cleared from the empty state', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Process instance key(s)'}));
		await userEvent.fill(screen.getByLabelText('Process instance key(s)'), 'abc');
		await userEvent.click(screen.getByRole('button', {name: 'Clear filters'}));
		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Process instance key(s)'}));

		await expect.element(screen.getByLabelText('Process instance key(s)')).toHaveValue('');
	});

	it('should move focus to the variables group when it is added from the menu', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Variables'}));

		await expect.element(screen.getByRole('group', {name: 'Variables'})).toHaveFocus();
	});

	it('should summarize a single stored non-equals condition with an edit entry point after a reload', async () => {
		setVariableConditions([{name: 'status', operator: 'notEqual', value: '"open"'}]);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await expect
			.element(screen.getByRole('list', {name: 'Active variable filters'}).getByText('status not equal "open"'))
			.toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Edit conditions'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
	});

	it('should show a single stored equals condition in the inline fields after a reload', async () => {
		setVariableConditions([{name: 'status', operator: 'equals', value: '"open"'}]);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('status');
		await expect.element(screen.getByRole('textbox', {name: 'Value'})).toHaveValue('"open"');
		await expect.element(screen.getByRole('list', {name: 'Active variable filters'})).not.toBeInTheDocument();
	});

	it('should show the contains warning next to the stored conditions', async () => {
		setVariableConditions([{name: 'status', operator: 'contains', value: 'open'}]);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await expect.element(screen.getByText(/"contains" searches only the first/)).toBeVisible();
	});

	it('should offer inline fields and an add condition button when the variables filter has no stored conditions', async () => {
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Variables'}));

		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Value'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Add condition'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Edit conditions'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('list', {name: 'Active variable filters'})).not.toBeInTheDocument();
	});

	it('should send the typed inline variable condition in the instances request', async ({worker}) => {
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?process=order&version=2&active=true`,
		});
		await userEvent.click(screen.getByRole('button', {name: 'More filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Variables'}));
		worker.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({
					filter: z.object({
						variables: z.tuple([
							z.strictObject({name: z.literal('status'), value: z.strictObject({$eq: z.literal('"open"')})}),
						]),
					}),
				}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '2251799813685249'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);

		await userEvent.fill(screen.getByRole('textbox', {name: 'Name'}), 'status');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Value'}), '"open"');

		await expect.element(screen.getByRole('link', {name: /View instance 2251799813685249/})).toBeVisible();
	});

	it('should stop sending the variable condition when the inline fields are cleared', async ({worker}) => {
		setVariableConditions([{name: 'status', operator: 'equals', value: '"open"'}]);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?process=order&version=2&active=true`,
		});
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('status');
		worker.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({filter: z.object({variables: z.never().optional()})}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '2251799813685250'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);

		await userEvent.clear(screen.getByRole('textbox', {name: 'Name'}));
		await userEvent.clear(screen.getByRole('textbox', {name: 'Value'}));

		await expect.element(screen.getByRole('link', {name: /View instance 2251799813685250/})).toBeVisible();
	});

	it('should switch from the inline fields to the condition list when the modal stores several conditions', async () => {
		setVariableConditions([{name: 'status', operator: 'equals', value: '"open"'}]);
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('status');

		setVariableConditions([
			{name: 'status', operator: 'equals', value: '"open"'},
			{name: 'retries', operator: 'exists', value: ''},
		]);

		await expect.element(screen.getByRole('list', {name: 'Active variable filters'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
	});

	it('should warn about filtering by many variable conditions', async () => {
		setVariableConditions([
			{name: 'variable0', operator: 'equals', value: '1'},
			{name: 'variable1', operator: 'equals', value: '1'},
			{name: 'variable2', operator: 'equals', value: '1'},
			{name: 'variable3', operator: 'equals', value: '1'},
			{name: 'variable4', operator: 'equals', value: '1'},
			{name: 'variable5', operator: 'equals', value: '1'},
			{name: 'variable6', operator: 'equals', value: '1'},
			{name: 'variable7', operator: 'equals', value: '1'},
		]);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});

		await expect.element(screen.getByText(/Filtering by many conditions can be slow/)).toBeVisible();
	});

	it('should clear the variable conditions when filters are reset', async () => {
		setVariableConditions([{name: 'status', operator: 'notEqual', value: '"open"'}]);
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});
		await expect.element(screen.getByRole('list', {name: 'Active variable filters'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Reset filters'}));

		await expect.element(screen.getByRole('button', {name: 'More filters'})).toBeVisible();
		await expect.element(screen.getByRole('list', {name: 'Active variable filters'})).not.toBeInTheDocument();
	});

	it('should remove the inline variable fields when filters are reset', async () => {
		setVariableConditions([{name: 'status', operator: 'equals', value: '"open"'}]);
		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: PATH});
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('status');

		await userEvent.click(screen.getByRole('button', {name: 'Reset filters'}));

		await expect.element(screen.getByRole('button', {name: 'More filters'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
	});

	it('should send the variable conditions in the instances request until the filters are reset', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({
					filter: z.object({
						variables: z.tuple([
							z.strictObject({name: z.literal('status'), value: z.strictObject({$eq: z.literal('"open"')})}),
						]),
					}),
				}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '2251799813685249'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		setVariableConditions([{name: 'status', operator: 'equals', value: '"open"'}]);
		const screen = await renderWithRouter(Harness, {
			path: PATH,
			initialEntry: `${PATH}?process=order&version=2&active=true`,
		});
		await expect.element(screen.getByRole('link', {name: /View instance 2251799813685249/})).toBeVisible();

		worker.use(
			mockQueryProcessInstancesEndpoint({
				schema: z.object({filter: z.object({variables: z.never().optional()})}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '2251799813685250'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Reset filters'}));

		await expect.element(screen.getByRole('link', {name: /View instance 2251799813685250/})).toBeVisible();
	});
});
