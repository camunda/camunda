/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, onTestFinished, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse, http} from 'msw';
import {queryElementInstancesRequestBodySchema} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {useParams, useRouterState} from '@tanstack/react-router';
import {
	mockCurrentUserEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockGetElementInstanceEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {createCallHierarchy} from '#/shared-test-modules/api-mocks/call-hierarchy';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {endpoints} from '#/shared/http/endpoints';
import {getStateLocally, storeStateLocally} from '#/shared/browser-storage/local-storage';
import {ProcessInstance} from './ProcessInstance';
import {processInstanceSearchSchema} from './processInstanceSearch';
import {InstanceDiagram} from './InstanceDiagram';
import {InstanceHistory} from './InstanceHistory';
import {ProcessInstanceOperations} from './ProcessInstanceOperations/ProcessInstanceOperations';

const PROCESS_INSTANCE_ID = '2251799813685280';
const PROCESS_XML_WITH_CALL_ACTIVITY =
	'<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="my-process"><callActivity id="call-activity" /></process></definitions>';
const PROCESS_XML_WITHOUT_CALL_ACTIVITY =
	'<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="my-process"><userTask id="user-task" /></process></definitions>';

function renderPage() {
	return renderWithRouter(() => <ProcessInstance processInstanceId={PROCESS_INSTANCE_ID} search={{}} />, {
		path: '/operate-carbon/processes/$processInstanceId/variables',
		initialEntry: `/operate-carbon/processes/${PROCESS_INSTANCE_ID}/variables`,
	});
}

function SelectionPage() {
	const search = useRouterState({select: (state) => state.location.search});
	return <ProcessInstance processInstanceId={PROCESS_INSTANCE_ID} search={processInstanceSearchSchema.parse(search)} />;
}

function HistoryPage() {
	const {processInstanceId = PROCESS_INSTANCE_ID} = useParams({strict: false});
	const search = useRouterState({select: (state) => state.location.search});
	return (
		<div style={{height: '700px', width: '1200px'}}>
			<ProcessInstance
				processInstanceId={processInstanceId}
				search={processInstanceSearchSchema.parse(search)}
				topPanel={<InstanceDiagram />}
				bottomPanel={<InstanceHistory />}
			/>
		</div>
	);
}

function ModificationPage() {
	const {processInstanceId = PROCESS_INSTANCE_ID} = useParams({strict: false});
	const search = useRouterState({select: (state) => state.location.search});
	return (
		<div style={{height: '700px', width: '1200px'}}>
			<ProcessInstance
				processInstanceId={processInstanceId}
				search={processInstanceSearchSchema.parse(search)}
				bottomPanel={<InstanceHistory />}
				headerOperations={<ProcessInstanceOperations />}
			/>
		</div>
	);
}

function renderModificationPage() {
	return renderWithRouter(ModificationPage, {
		path: '/operate-carbon/processes/$processInstanceId/$',
		initialEntry: `/operate-carbon/processes/${PROCESS_INSTANCE_ID}/variables?elementId=user-task`,
	});
}

function getProcessInstancePageHandlers({
	processInstance = createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID}),
	callHierarchy = [],
	processDefinitions = createQueryProcessDefinitionsResponse(),
	waitStateItems = [],
	currentUser = createCurrentUser(),
	processXml = PROCESS_XML_WITH_CALL_ACTIVITY,
}: {
	processInstance?: ReturnType<typeof createProcessInstance>;
	callHierarchy?: ReturnType<typeof createCallHierarchy>[];
	processDefinitions?: ReturnType<typeof createQueryProcessDefinitionsResponse>;
	waitStateItems?: {elementId: string; waitingCount: number}[];
	currentUser?: ReturnType<typeof createCurrentUser>;
	processXml?: string;
} = {}) {
	return [
		mockQueryElementInstancesEndpoint({successResponse: HttpResponse.json(createQueryElementInstancesResponse())}),
		mockCurrentUserEndpoint({successResponse: HttpResponse.json(currentUser)}),
		mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json(processInstance)}),
		mockQueryProcessDefinitionsEndpoint({successResponse: HttpResponse.json(processDefinitions)}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(processXml)}),
		mockGetProcessInstanceCallHierarchyEndpoint({
			successResponse: HttpResponse.json(callHierarchy),
		}),
		mockGetProcessInstanceWaitStateStatisticsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: waitStateItems})),
		}),
		mockQueryBatchOperationItemsEndpoint({successResponse: HttpResponse.json(createPaginatedResponse())}),
		mockGetProcessInstanceStatisticsEndpoint({successResponse: HttpResponse.json({items: []})}),
	] as const;
}

describe('<ProcessInstance />', () => {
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
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		localStorage.setItem('operate.hideProcessInstanceHelperModal', 'true');
	});

	afterEach(async () => {
		await cleanup();
		vi.useRealTimers();
		vi.restoreAllMocks();
		sessionStorage.clear();
		localStorage.clear();
		notificationsStore.reset();
	});

	it('should render the shell with header and breadcrumb', async ({worker}) => {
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
		const processInstance = createProcessInstance({
			processInstanceKey: PROCESS_INSTANCE_ID,
			processDefinitionName: 'Order',
			tenantId: 'tenant-a',
		});

		worker.use(
			...getProcessInstancePageHandlers({
				processInstance,
				currentUser: createCurrentUser({tenants: [{tenantId: 'tenant-a', name: 'Tenant A', description: null}]}),
				waitStateItems: [{elementId: processInstance.processDefinitionId, waitingCount: 2}],
				callHierarchy: [
					createCallHierarchy({processInstanceKey: '1', processDefinitionName: 'Root Process'}),
					createCallHierarchy({processInstanceKey: '2', processDefinitionName: 'Parent Process'}),
					createCallHierarchy({processInstanceKey: PROCESS_INSTANCE_ID, processDefinitionName: 'Order'}),
				],
			}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByRole('heading', {name: 'Operate Process Instance'})).toBeInTheDocument();
		await expect
			.element(screen.getByRole('link', {name: 'View Process Root Process - Instance 1'}))
			.toHaveAttribute('href', '/operate-carbon/processes/1');
		await expect
			.element(screen.getByRole('link', {name: 'View Process Parent Process - Instance 2'}))
			.toHaveAttribute('href', '/operate-carbon/processes/2');
		await expect.element(screen.getByText('Start Date')).toBeVisible();
		await expect.element(screen.getByText('2 waiting')).toBeVisible();
		await expect.element(screen.getByText('Tenant', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Tenant A', {exact: true})).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: /View process .*Tenant A/}))
			.toHaveAttribute('href', expect.stringContaining('tenantId=tenant-a'));
	});

	it.for([200, 403])('should open the details tab on first selection with XML status %i', async (status, {worker}) => {
		worker.use(...getProcessInstancePageHandlers());
		if (status === 403) {
			worker.use(
				mockGetProcessDefinitionXmlEndpoint({
					successResponse: HttpResponse.json(createProblemDetails({status}), {status}),
				}),
			);
		}
		const screen = await renderWithRouter(SelectionPage, {
			path: '/operate-carbon/processes/$processInstanceId/variables',
			initialEntry: `/operate-carbon/processes/${PROCESS_INSTANCE_ID}/variables`,
		});
		await expect.element(screen.getByTestId('instance-header')).toBeVisible();

		await screen.router.navigate({to: '.', search: {elementId: 'call-activity'}});

		await expect
			.poll(() => screen.router.state.location.pathname)
			.toBe(`/operate/processes/${PROCESS_INSTANCE_ID}/details`);
	});

	it('should reset history without losing diagram selection cleanup on an assembled instance transition', async ({
		worker,
	}) => {
		const instance = createProcessInstance({state: 'COMPLETED', tenantId: 'tenant-a'});
		const next = createProcessInstance({
			processInstanceKey: '2251799813685290',
			processDefinitionName: 'Next Process',
			state: 'COMPLETED',
			tenantId: 'tenant-a',
		});
		worker.use(
			...processInstanceHeaderHandlers(instance),
			mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(createElementInstance())}),
		);
		const historyItems = (owner: string) =>
			Array.from({length: 100}, (_, index) =>
				createElementInstance({
					processInstanceKey: owner,
					elementInstanceKey: String(
						BigInt(owner === instance.processInstanceKey ? '2251799813786000' : '2251799813796000') + BigInt(index),
					),
					elementId: 'task-1',
					state: 'COMPLETED',
				}),
			);
		worker.use(
			http.post(endpoints.queryElementInstances({}).url, async ({request}) => {
				const owner = queryElementInstancesRequestBodySchema.parse(await request.json()).filter
					?.elementInstanceScopeKey;
				if (typeof owner !== 'string') {
					throw new Error('Expected a history scope key');
				}
				return HttpResponse.json(createQueryElementInstancesResponse(historyItems(owner)));
			}),
		);
		const screen = await renderWithRouter(HistoryPage, {
			path: '/operate-carbon/processes/$processInstanceId/variables',
			initialEntry: `/operate-carbon/processes/${instance.processInstanceKey}/variables?elementId=task-1&elementInstanceKey=2251799813685281&anchorElementId=task-1&isMultiInstanceBody=true&isPlaceholder=false&tenantId=tenant-a`,
		});
		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();
		await expect.element(screen.getByRole('treeitem', {name: 'My Process'})).toBeVisible();
		await userEvent.click(screen.getByText('End date', {exact: true}));
		await userEvent.click(screen.getByText('Execution count', {exact: true}));
		await expect.element(screen.getByRole('switch', {name: 'End date'})).toBeChecked();
		await expect.element(screen.getByRole('switch', {name: 'Execution count'})).toBeChecked();
		const historyTop = screen.getByRole('treeitem', {name: 'My Process'}).element().getBoundingClientRect().top;
		await userEvent.wheel(screen.getByRole('region', {name: 'Instance History'}), {delta: {y: 500}});
		await expect
			.poll(() => screen.getByRole('treeitem', {name: 'My Process'}).element().getBoundingClientRect().top)
			.toBeLessThan(historyTop);
		screen.queryClient.setQueryData(['processInstance', next.processInstanceKey], next);
		screen.queryClient.setQueryData(
			['instanceHistory', next.processInstanceKey, next.processInstanceKey, 0, 0],
			createQueryElementInstancesResponse(historyItems(next.processInstanceKey)),
		);
		worker.use(mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json(next)}));

		await screen.router.navigate({
			to: '/operate-carbon/processes/$processInstanceId/variables',
			params: {processInstanceId: next.processInstanceKey},
			search: true,
		});

		await expect.element(screen.getByRole('treeitem', {name: 'Next Process'})).toBeVisible();
		await expect.poll(() => screen.router.state.location.search).toEqual({tenantId: 'tenant-a'});
		await expect.element(screen.getByRole('switch', {name: 'End date'})).not.toBeChecked();
		await expect.element(screen.getByRole('switch', {name: 'Execution count'})).not.toBeChecked();
		await expect
			.poll(() => screen.getByRole('treeitem', {name: 'Next Process'}).element().getBoundingClientRect().top)
			.toBe(historyTop);
	});

	it('should open the details tab when switching to a call activity before XML loads', async ({worker}) => {
		let releaseXml!: () => void;
		const pendingXml = new Promise<void>((resolve) => {
			releaseXml = resolve;
		});
		onTestFinished(releaseXml);
		worker.use(
			http.get(endpoints.getProcessDefinitionXml({processDefinitionKey: '2251799813685279'}).url, async () => {
				await pendingXml;
				return HttpResponse.text(PROCESS_XML_WITH_CALL_ACTIVITY);
			}),
			...getProcessInstancePageHandlers(),
		);
		const screen = await renderWithRouter(SelectionPage, {
			path: '/operate-carbon/processes/$processInstanceId/variables',
			initialEntry: `/operate-carbon/processes/${PROCESS_INSTANCE_ID}/variables?elementId=user-task`,
		});
		await expect
			.poll(() => screen.queryClient.getQueryState(['processInstance', PROCESS_INSTANCE_ID])?.status)
			.toBe('success');
		await expect.element(screen.getByTestId('instance-header-skeleton')).toBeVisible();

		await screen.router.navigate({to: '.', search: {elementId: 'call-activity'}});
		expect(screen.router.state.location.pathname).toBe(`/operate-carbon/processes/${PROCESS_INSTANCE_ID}/variables`);
		releaseXml();

		await expect
			.poll(() => screen.router.state.location.pathname)
			.toBe(`/operate/processes/${PROCESS_INSTANCE_ID}/details`);
	});

	it('should redirect to processes and notify when the process instance is not found', async ({worker}) => {
		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 400}), {status: 400}),
			}),
		);

		const screen = await renderPage();

		await expect.poll(() => screen.router.state.location.pathname).toBe('/operate-carbon/processes');
		expect(screen.router.state.location.search).toMatchObject({
			active: true,
			incidents: true,
			suspended: true,
			completed: false,
			canceled: false,
		});
		await expect
			.poll(() => notificationsStore.notifications.map((notification) => notification.title))
			.toContain(`Instance ${PROCESS_INSTANCE_ID} could not be found`);
	});

	it('should recover from an initial generic instance read error', async ({worker}) => {
		vi.useFakeTimers();
		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);

		const screen = await renderPage();
		await vi.advanceTimersByTimeAsync(7000);
		await expect.element(screen.getByRole('heading', {name: 'Something went wrong'})).toBeVisible();

		worker.use(...getProcessInstancePageHandlers());
		await userEvent.click(screen.getByRole('button', {name: 'Try again'}));

		await expect.element(screen.getByTestId('instance-header')).toBeVisible();
		await expect.element(screen.getByRole('heading', {name: 'Something went wrong'})).not.toBeInTheDocument();
	});

	it('should preserve cached instance content after a failed refetch', async ({worker}) => {
		vi.useFakeTimers();
		worker.use(...getProcessInstancePageHandlers());
		const screen = await renderPage();
		await expect.element(screen.getByTestId('instance-header')).toBeVisible();

		worker.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const refetch = screen.queryClient.invalidateQueries({queryKey: ['processInstance', PROCESS_INSTANCE_ID]});
		let isRefetchSettled = false;
		void refetch.finally(() => {
			isRefetchSettled = true;
		});
		await expect
			.poll(
				async () => {
					await vi.advanceTimersByTimeAsync(1000);
					return isRefetchSettled;
				},
				{timeout: 15_000},
			)
			.toBe(true);

		await expect.element(screen.getByTestId('instance-header')).toBeVisible();
		await expect.element(screen.getByRole('heading', {name: 'Something went wrong'})).not.toBeInTheDocument();
	});

	it('should preserve the instance header when wait-state statistics fail', async ({worker}) => {
		worker.use(...getProcessInstancePageHandlers());
		worker.use(
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByTestId('instance-header')).toBeVisible();
		await expect.element(screen.getByRole('heading', {name: 'Something went wrong'})).not.toBeInTheDocument();
	});

	it('should link to called instances and expand the process filters panel', async ({worker}) => {
		storeStateLocally('operate.panelStates', {
			isProcessesFiltersCollapsed: true,
			isProcessInstanceOperationsCollapsed: true,
		});
		worker.use(...getProcessInstancePageHandlers());

		const screen = await renderPage();
		const calledInstancesLink = screen.getByRole('link', {name: 'View all called instances'});

		await expect.element(screen.getByText('Called Instances', {exact: true})).toBeVisible();
		await expect
			.element(calledInstancesLink)
			.toHaveAttribute('href', expect.stringContaining(`parentProcessInstanceKey=%22${PROCESS_INSTANCE_ID}%22`));

		await userEvent.click(calledInstancesLink);

		expect(getStateLocally('operate.panelStates')).toEqual({
			isProcessesFiltersCollapsed: false,
			isProcessInstanceOperationsCollapsed: true,
		});
	});

	it('should show no called instances when the process has no call activities', async ({worker}) => {
		worker.use(...getProcessInstancePageHandlers({processXml: PROCESS_XML_WITHOUT_CALL_ACTIVITY}));

		const screen = await renderPage();

		await expect.element(screen.getByText('Called Instances', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'None'})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'View all called instances'})).not.toBeInTheDocument();
	});

	it('should show the draining tag when this version is draining', async ({worker}) => {
		const processInstance = createProcessInstance({
			processInstanceKey: PROCESS_INSTANCE_ID,
			processDefinitionId: 'order-process',
			processDefinitionName: 'Order',
			hasIncident: true,
		});
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json({
					items: [],
					page: {totalItems: 3, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			}),
			...getProcessInstancePageHandlers({
				processInstance,
				processDefinitions: createQueryProcessDefinitionsResponse({
					items: [
						createProcessDefinition({
							processDefinitionId: 'order-process',
							processDefinitionKey: processInstance.processDefinitionKey,
							state: 'DRAINING',
						}),
					],
				}),
			}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText('3 incidents')).toBeVisible();
		await expect.element(screen.getByTestId('draining-tag')).toBeVisible();
	});

	it('should not show the draining tag when only another version is draining', async ({worker}) => {
		const processInstance = createProcessInstance({
			processInstanceKey: PROCESS_INSTANCE_ID,
			processDefinitionId: 'order-process',
			processDefinitionName: 'Order',
			hasIncident: true,
		});
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json({
					items: [],
					page: {totalItems: 3, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			}),
			...getProcessInstancePageHandlers({
				processInstance,
				processDefinitions: createQueryProcessDefinitionsResponse({
					items: [
						createProcessDefinition({
							processDefinitionId: 'order-process',
							processDefinitionKey: '999',
							state: 'DRAINING',
						}),
					],
				}),
			}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText('3 incidents')).toBeVisible();
		await expect.element(screen.getByTestId('draining-tag')).not.toBeInTheDocument();
	});

	describe('modification mode', () => {
		const modifyButton = `Modify Instance ${PROCESS_INSTANCE_ID}`;

		it('should enter modification mode from the helper and leave it by discarding', async ({worker}) => {
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderModificationPage();

			await userEvent.click(screen.getByRole('button', {name: modifyButton}));
			await userEvent.click(
				screen
					.getByRole('dialog', {name: 'Process Instance Modification Mode'})
					.getByRole('button', {name: 'Continue'}),
			);

			await expect
				.element(screen.getByRole('heading', {name: 'Operate Process Instance - Modification Mode'}))
				.toBeInTheDocument();
			await expect.element(screen.getByText('Process Instance Modification Mode')).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Review Modifications'})).toBeDisabled();
			await expect.element(screen.getByRole('button', {name: modifyButton})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('switch', {name: 'End date'})).not.toBeInTheDocument();
			await expect.poll(() => screen.router.state.location.search).toEqual({});

			await userEvent.click(screen.getByRole('button', {name: 'Discard All'}));
			await userEvent.click(
				screen.getByRole('dialog', {name: 'Discard Modifications'}).getByRole('button', {name: 'Discard'}),
			);

			await expect.element(screen.getByRole('heading', {name: 'Operate Process Instance'})).toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'Discard All'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: modifyButton})).toBeVisible();
		});

		it('should keep modification mode across tabs and ask before leaving the instance', async ({worker}) => {
			localStorage.setItem('sharedState', JSON.stringify({hideModificationHelperModal: true}));
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderModificationPage();
			await userEvent.click(screen.getByRole('button', {name: modifyButton}));

			void screen.router.navigate({
				to: '/operate-carbon/processes/$processInstanceId/$',
				params: {processInstanceId: PROCESS_INSTANCE_ID, _splat: 'incidents'},
			});
			await expect
				.poll(() => screen.router.state.location.pathname)
				.toBe(`/operate-carbon/processes/${PROCESS_INSTANCE_ID}/incidents`);
			await expect.element(screen.getByRole('dialog', {name: 'Leave Modification Mode'})).not.toBeInTheDocument();

			void screen.router.navigate({
				to: '/operate-carbon/processes/$processInstanceId/$',
				params: {processInstanceId: '2251799813685299', _splat: 'variables'},
			});
			await userEvent.click(
				screen.getByRole('dialog', {name: 'Leave Modification Mode'}).getByRole('button', {name: 'Stay'}),
			);

			await expect.element(screen.getByRole('dialog', {name: 'Leave Modification Mode'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'Discard All'})).toBeVisible();
			expect(screen.router.state.location.pathname).toBe(`/operate-carbon/processes/${PROCESS_INSTANCE_ID}/incidents`);
		});

		it('should not restore modification mode when returning to a left instance', async ({worker}) => {
			localStorage.setItem('sharedState', JSON.stringify({hideModificationHelperModal: true}));
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderModificationPage();
			await userEvent.click(screen.getByRole('button', {name: modifyButton}));
			await expect.element(screen.getByRole('button', {name: 'Discard All'})).toBeVisible();

			void screen.router.navigate({
				to: '/operate-carbon/processes/$processInstanceId/$',
				params: {processInstanceId: '2251799813685299', _splat: 'variables'},
			});
			await userEvent.click(
				screen.getByRole('dialog', {name: 'Leave Modification Mode'}).getByRole('button', {name: 'Leave'}),
			);
			await expect.element(screen.getByRole('button', {name: 'Discard All'})).not.toBeInTheDocument();
			screen.router.history.back();

			await expect.element(screen.getByRole('button', {name: modifyButton})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Discard All'})).not.toBeInTheDocument();
		});

		it('should skip the helper once it was dismissed for next time', async ({worker}) => {
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderModificationPage();

			await userEvent.click(screen.getByRole('button', {name: modifyButton}));
			const helper = screen.getByRole('dialog', {name: 'Process Instance Modification Mode'});
			await userEvent.click(helper.getByText("Don't show this message next time"));
			await userEvent.click(helper.getByRole('button', {name: 'Continue'}));
			await userEvent.click(screen.getByRole('button', {name: 'Discard All'}));
			await userEvent.click(
				screen.getByRole('dialog', {name: 'Discard Modifications'}).getByRole('button', {name: 'Discard'}),
			);
			await userEvent.click(screen.getByRole('button', {name: modifyButton}));

			await expect.element(screen.getByRole('button', {name: 'Discard All'})).toBeVisible();
			await expect
				.element(screen.getByRole('dialog', {name: 'Process Instance Modification Mode'}))
				.not.toBeInTheDocument();
		});

		it('should skip the helper when it was dismissed in legacy Operate', async ({worker}) => {
			localStorage.setItem('sharedState', JSON.stringify({hideModificationHelperModal: true}));
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderModificationPage();

			await userEvent.click(screen.getByRole('button', {name: modifyButton}));

			await expect.element(screen.getByRole('button', {name: 'Discard All'})).toBeVisible();
		});
	});

	describe('helper modal', () => {
		beforeEach(() => {
			localStorage.removeItem('operate.hideProcessInstanceHelperModal');
		});

		it('should show what moved on the first visit and not again once dismissed', async ({worker}) => {
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderPage();

			const helper = screen.getByRole('dialog', {name: "Here's what moved in Operate"});
			await expect.element(helper).toBeVisible();
			await userEvent.click(helper.getByRole('button', {name: 'Got it'}));
			await expect.element(helper).not.toBeInTheDocument();

			await screen.unmount();
			const nextVisit = await renderPage();

			await expect.element(nextVisit.getByText(PROCESS_INSTANCE_ID, {exact: true})).toBeVisible();
			await expect
				.element(nextVisit.getByRole('dialog', {name: "Here's what moved in Operate"}))
				.not.toBeInTheDocument();
		});

		it('should not show what moved when it was dismissed in legacy Operate', async ({worker}) => {
			localStorage.setItem('sharedState', JSON.stringify({hideProcessInstanceHelperModal: true}));
			worker.use(...getProcessInstancePageHandlers());
			const screen = await renderPage();

			await expect.element(screen.getByText(PROCESS_INSTANCE_ID, {exact: true})).toBeVisible();
			await expect.element(screen.getByRole('dialog', {name: "Here's what moved in Operate"})).not.toBeInTheDocument();
		});
	});
});
