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
import {HttpResponse} from 'msw';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {getStateLocally, storeStateLocally} from '#/shared/browser-storage/local-storage';
import {ProcessInstanceContext} from '../useProcessInstancePage';
import {ProcessInstanceHeader} from './ProcessInstanceHeader';

const PROCESS_INSTANCE_ID = '2251799813685249';
const PROCESS_XML_WITH_CALL_ACTIVITY =
	'<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="my-process"><callActivity id="call-activity" /></process></definitions>';

const drainingDefinitionHandler = (overrides: Parameters<typeof createProcessDefinition>[0]) =>
	mockQueryProcessDefinitionsEndpoint({
		successResponse: HttpResponse.json(
			createQueryProcessDefinitionsResponse({
				items: [createProcessDefinition({...overrides, state: 'DRAINING'})],
			}),
		),
	});

function renderHeader(instance: ReturnType<typeof createProcessInstance>) {
	return renderWithRouter(
		() => (
			<ProcessInstanceContext
				value={{processInstanceId: instance.processInstanceKey, processInstance: instance, search: {}, selection: {}}}
			>
				<ProcessInstanceHeader operations={<button type="button">Operation slot</button>} />
			</ProcessInstanceContext>
		),
		{
			path: '/operate/processes/$processInstanceId',
			initialEntry: `/operate/processes/${instance.processInstanceKey}`,
		},
	);
}

function renderHeaderPair(
	thisVersion: ReturnType<typeof createProcessInstance>,
	otherVersion: ReturnType<typeof createProcessInstance>,
) {
	return renderWithRouter(
		() => (
			<>
				<section role="region" aria-label="This version">
					<ProcessInstanceContext
						value={{
							processInstanceId: thisVersion.processInstanceKey,
							processInstance: thisVersion,
							search: {},
							selection: {},
						}}
					>
						<ProcessInstanceHeader operations={<button type="button">Operation slot</button>} />
					</ProcessInstanceContext>
				</section>
				<section role="region" aria-label="Other version">
					<ProcessInstanceContext
						value={{
							processInstanceId: otherVersion.processInstanceKey,
							processInstance: otherVersion,
							search: {},
							selection: {},
						}}
					>
						<ProcessInstanceHeader operations={<button type="button">Operation slot</button>} />
					</ProcessInstanceContext>
				</section>
			</>
		),
		{
			path: '/operate/processes/$processInstanceId',
			initialEntry: `/operate/processes/${thisVersion.processInstanceKey}`,
		},
	);
}

describe('<ProcessInstanceHeader /> (DS)', () => {
	beforeEach(() => {
		vi.spyOn(window, 'matchMedia').mockImplementation((query) => ({
			matches: false,
			media: query,
			onchange: null,
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			addListener: vi.fn(),
			removeListener: vi.fn(),
			dispatchEvent: vi.fn(),
		}));
		sessionStorage.setItem(
			'clientConfig',
			JSON.stringify(
				createSystemConfiguration({
					deployment: {
						isMultiTenancyEnabled: true,
						isTenantsApiEnabled: false,
						isWaitStatesEnabled: true,
						maxRequestSize: 0,
					},
				}),
			),
		);
	});

	afterEach(async () => {
		await cleanup();
		vi.restoreAllMocks();
		sessionStorage.clear();
		localStorage.clear();
	});

	it('should render the instance details, tenant, waiting status, and operations slot', async ({worker}) => {
		const instance = createProcessInstance({
			processInstanceKey: PROCESS_INSTANCE_ID,
			processDefinitionName: 'Order',
			processDefinitionVersionTag: 'v1-tag',
			businessId: 'order-4711',
			tenantId: 'tenant-a',
		});
		worker.use(
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({items: [{elementId: instance.processDefinitionId, waitingCount: 2}]}),
				),
			}),
			...processInstanceHeaderHandlers(instance),
		);

		const screen = await renderHeader(instance);

		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(screen.getByText('Order', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('2 waiting')).toBeVisible();
		await expect.element(screen.getByText('Tenant A', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('v1-tag')).toBeVisible();
		await expect.element(screen.getByText('order-4711')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Operation slot'})).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: /View process .*Tenant A/}))
			.toHaveAttribute('href', expect.stringContaining('tenantId=tenant-a'));
	});

	it('should hide the waiting badge and keep the instance details when the waiting status cannot be loaded', async ({
		worker,
	}) => {
		const instance = createProcessInstance({
			processInstanceKey: PROCESS_INSTANCE_ID,
			processDefinitionName: 'Order',
			processDefinitionVersionTag: 'v1-tag',
			businessId: 'order-4711',
			tenantId: 'tenant-a',
		});
		worker.use(
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json({}, {status: 500}),
			}),
			...processInstanceHeaderHandlers(instance),
		);
		const screen = await renderHeader(instance);

		await expect.element(screen.getByRole('table')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Operation slot'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /View process .*Tenant A/})).toBeVisible();
		await expect.element(screen.getByText(/\bwaiting\b/i)).not.toBeInTheDocument();
		await expect.element(screen.getByRole('alert')).not.toBeInTheDocument();
	});

	it('should link to called instances and expand the process filters panel', async ({worker}) => {
		storeStateLocally('operate.panelStates', {
			isProcessesFiltersCollapsed: true,
			isProcessInstanceOperationsCollapsed: true,
		});
		const instance = createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID});
		worker.use(
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(PROCESS_XML_WITH_CALL_ACTIVITY)}),
			...processInstanceHeaderHandlers(instance),
		);

		const screen = await renderHeader(instance);
		const calledInstancesLink = screen.getByRole('link', {name: 'View all called instances'});

		await expect
			.element(calledInstancesLink)
			.toHaveAttribute('href', expect.stringContaining(`parentProcessInstanceKey=%22${PROCESS_INSTANCE_ID}%22`));

		await userEvent.click(calledInstancesLink);

		expect(getStateLocally('operate.panelStates')).toEqual({
			isProcessesFiltersCollapsed: false,
			isProcessInstanceOperationsCollapsed: true,
		});
	});
	it('should show the draining tag when this version of the process is draining', async ({worker}) => {
		const instance = createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, processDefinitionKey: 'key-this'});
		worker.use(
			drainingDefinitionHandler({processDefinitionKey: 'key-this'}),
			...processInstanceHeaderHandlers(instance),
		);

		const screen = await renderHeader(instance);

		await expect.element(screen.getByText('Draining', {exact: true})).toBeVisible();
	});

	it('should not show the draining tag when another version of the process is draining', async ({worker}) => {
		const instance = createProcessInstance({
			processInstanceKey: PROCESS_INSTANCE_ID,
			processDefinitionKey: 'key-this',
			processDefinitionName: 'This version',
		});
		const otherInstance = createProcessInstance({
			processInstanceKey: `${PROCESS_INSTANCE_ID}-other`,
			processDefinitionKey: 'key-other',
			processDefinitionName: 'Other version',
			processDefinitionId: instance.processDefinitionId,
		});
		worker.use(
			drainingDefinitionHandler({
				processDefinitionKey: 'key-other',
				processDefinitionId: instance.processDefinitionId,
				version: instance.processDefinitionVersion + 1,
			}),
			...processInstanceHeaderHandlers(instance),
			...processInstanceHeaderHandlers(otherInstance),
		);

		const screen = await renderHeaderPair(instance, otherInstance);
		const thisVersionHeader = screen.getByRole('region', {name: 'This version'});
		const otherVersionHeader = screen.getByRole('region', {name: 'Other version'});

		await expect.element(otherVersionHeader.getByText('Draining', {exact: true})).toBeVisible();
		await expect.element(thisVersionHeader.getByText('Draining', {exact: true})).not.toBeInTheDocument();
	});

	it('should show none instead of a called instances link when the process has no call activity', async ({worker}) => {
		const instance = createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID});
		worker.use(...processInstanceHeaderHandlers(instance));

		const screen = await renderHeader(instance);

		await expect.element(screen.getByText('None', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View all called instances'})).not.toBeInTheDocument();
	});
});
