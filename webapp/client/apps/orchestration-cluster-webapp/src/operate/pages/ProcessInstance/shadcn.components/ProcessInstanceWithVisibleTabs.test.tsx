/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse, http} from 'msw';
import {useRouterState} from '@tanstack/react-router';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockGetProcessInstanceWaitStateStatisticsEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryElementInstanceIncidentsEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createIncident} from '#/shared-test-modules/api-mocks/incidents';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {storeSessionState} from '#/shared/browser-storage/session-storage';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {ProcessInstancePageProvider} from '../ProcessInstancePageProvider';
import {processInstanceSearchSchema} from '../processInstanceSearch';
import {isModificationModeEnabled} from '../modifications/modificationSelectors';
import {initialModificationState, modificationReducer} from '../modifications/modificationReducer';
import {InstanceHistory} from './InstanceHistory';
import {ProcessInstanceWithVisibleTabs} from './ProcessInstanceWithVisibleTabs';
import {getProcessInstanceTabFromPath} from './processInstanceTabs';

const PROCESS_INSTANCE_ID = '2251799813685280';

const DIAGRAM_XML = `<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" id="Definitions_1" targetNamespace="http://bpmn.io/schema/bpmn">
<bpmn:process id="Process_1" isExecutable="false"><bpmn:userTask id="task_1" /><bpmn:callActivity id="call_1" /></bpmn:process>
<bpmndi:BPMNDiagram id="Diagram_1"><bpmndi:BPMNPlane id="Plane_1" bpmnElement="Process_1">
<bpmndi:BPMNShape id="task_di" bpmnElement="task_1"><dc:Bounds x="200" y="100" width="100" height="80" /></bpmndi:BPMNShape>
<bpmndi:BPMNShape id="call_di" bpmnElement="call_1"><dc:Bounds x="350" y="100" width="100" height="80" /></bpmndi:BPMNShape>
</bpmndi:BPMNPlane></bpmndi:BPMNDiagram></bpmn:definitions>`;

beforeEach(() => {
	storeSessionState('clientConfig', createSystemConfiguration());
});

afterEach(async () => {
	await cleanup();
});

type ShellProps = {
	activeTab?: React.ComponentProps<typeof ProcessInstanceWithVisibleTabs>['activeTab'];
	hasIncident?: boolean;
	search?: Record<string, string>;
};

const ProcessInstanceShell: React.FC<ShellProps> = ({activeTab = 'variables', hasIncident = false, search = {}}) => (
	<div style={{height: '400px'}} className="flex flex-col">
		<ProcessInstancePageProvider
			processInstanceId={PROCESS_INSTANCE_ID}
			processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, hasIncident})}
			search={processInstanceSearchSchema.parse(search)}
		>
			<ProcessInstanceWithVisibleTabs activeTab={activeTab} header={<p>Header</p>}>
				<p>Tab content</p>
			</ProcessInstanceWithVisibleTabs>
		</ProcessInstancePageProvider>
	</div>
);

const noWaitStates = mockGetProcessInstanceWaitStateStatisticsEndpoint({
	successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
});

const renderShell = (props: ShellProps, tab = '') =>
	renderWithRouter(() => <ProcessInstanceShell {...props} />, {
		path: '/operate/processes/$processInstanceId',
		initialEntry: `/operate/processes/${PROCESS_INSTANCE_ID}${tab}`,
	});

const ProcessInstanceWithResolvableIncidents: React.FC = () => {
	const [hasIncident, setHasIncident] = useState(true);

	return (
		<div style={{height: '400px'}} className="flex flex-col">
			<button type="button" onClick={() => setHasIncident(false)}>
				Resolve incidents
			</button>
			<ProcessInstancePageProvider
				processInstanceId={PROCESS_INSTANCE_ID}
				processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, hasIncident})}
				search={processInstanceSearchSchema.parse({})}
			>
				<ProcessInstanceWithVisibleTabs activeTab="variables" header={<p>Header</p>} />
			</ProcessInstancePageProvider>
		</div>
	);
};

const SelectionShell: React.FC<{
	hasIncident?: boolean;
	isDesktop?: boolean;
	isModificationModeEnabled?: boolean;
	activeTab?: React.ComponentProps<typeof ProcessInstanceWithVisibleTabs>['activeTab'];
}> = ({hasIncident = false, isDesktop = true, isModificationModeEnabled: isModificationModeOn = false, activeTab}) => {
	const {pathname, search} = useRouterState({
		select: (state) => ({pathname: state.location.pathname, search: state.location.search}),
	});
	const modificationState = isModificationModeOn
		? modificationReducer(initialModificationState, {type: 'enableModificationMode'})
		: initialModificationState;
	const selectedTab = activeTab ?? getProcessInstanceTabFromPath(pathname);

	return (
		<div style={{height: '400px'}} className="flex flex-col">
			<ProcessInstancePageProvider
				processInstanceId={PROCESS_INSTANCE_ID}
				processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID, hasIncident})}
				search={processInstanceSearchSchema.parse(search)}
				modification={{
					state: modificationState,
					isModificationModeEnabled: isModificationModeEnabled(modificationState),
					dispatch: () => {},
				}}
			>
				<ProcessInstanceWithVisibleTabs
					activeTab={selectedTab}
					isDesktop={isDesktop}
					historyPanel={isDesktop ? <InstanceHistory /> : undefined}
					header={<p>Header</p>}
				>
					{selectedTab === 'history' ? <InstanceHistory /> : <p>Tab content</p>}
				</ProcessInstanceWithVisibleTabs>
			</ProcessInstancePageProvider>
		</div>
	);
};

const PROCESS_PATH = `/operate/processes/${PROCESS_INSTANCE_ID}`;

const renderSelectionShell = (
	props: React.ComponentProps<typeof SelectionShell>,
	{search = '', tab = 'variables'}: {search?: string; tab?: string} = {},
) =>
	renderWithRouter(() => <SelectionShell {...props} />, {
		path: '/operate/processes/$processInstanceId/$',
		initialEntry: `${PROCESS_PATH}/${tab}${search}`,
	});

const historyElements = [
	createElementInstance({
		elementId: 'task_1',
		elementInstanceKey: '2251799813685281',
		elementName: 'Task 1',
		hasIncident: true,
	}),
	createElementInstance({elementId: 'task_2', elementInstanceKey: '2251799813685282', elementName: 'Task 2'}),
	createElementInstance({
		elementId: 'call_1',
		elementInstanceKey: '2251799813685283',
		elementName: 'Call activity',
	}),
];

const selectionHandlers = [
	noWaitStates,
	mockQueryElementInstancesEndpoint({
		successResponse: HttpResponse.json(createQueryElementInstancesResponse(historyElements)),
	}),
	http.get('*/v2/element-instances/:elementInstanceKey', ({params}: {params: Record<string, string>}) => {
		const matched = historyElements.find((element) => element.elementInstanceKey === String(params.elementInstanceKey));
		return matched === undefined ? new HttpResponse(null, {status: 404}) : HttpResponse.json(matched);
	}),
	mockGetProcessInstanceStatisticsEndpoint({
		successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
	}),
	mockQueryBatchOperationItemsEndpoint({
		successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
	}),
	mockQueryElementInstanceIncidentsEndpoint({
		successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
	}),
	mockQueryProcessInstanceIncidentsEndpoint({
		successResponse: HttpResponse.json(
			createPaginatedResponse({
				items: [createIncident()],
				page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
			}),
		),
	}),
] as const;

const expectSelectedTab = async (screen: Awaited<ReturnType<typeof renderSelectionShell>>, name: string | RegExp) => {
	await expect.element(screen.getByRole('tab', {name})).toHaveAttribute('aria-selected', 'true');
};

describe('<ProcessInstanceWithVisibleTabs /> element selection tab redirect', () => {
	it.beforeEach(({worker}) => {
		worker.use(mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(DIAGRAM_XML)}));
	});

	it('should open the incidents tab on desktop when the first element is selected and the instance has an incident', async ({
		worker,
	}) => {
		worker.use(...selectionHandlers);
		const screen = await renderSelectionShell({hasIncident: true});
		const taskItem = screen.getByRole('treeitem', {name: /Task 1/});
		await expect.element(taskItem).toBeVisible();

		await userEvent.click(taskItem);

		await expectSelectedTab(screen, /^Incidents/);
	});

	it('should open the details tab on desktop when the first element is selected and the instance has no incident', async ({
		worker,
	}) => {
		worker.use(...selectionHandlers);
		const screen = await renderSelectionShell({});
		const taskItem = screen.getByRole('treeitem', {name: /Task 2/});
		await expect.element(taskItem).toBeVisible();

		await userEvent.click(taskItem);

		await expectSelectedTab(screen, 'Details');
	});

	it('should open the details tab when switching to a call activity', async ({worker}) => {
		worker.use(...selectionHandlers);
		const screen = await renderSelectionShell({}, {search: '?elementId=task_2'});
		const callActivityItem = screen.getByRole('treeitem', {name: /Call activity/});
		await expect.element(callActivityItem).toBeVisible();

		await userEvent.click(callActivityItem);

		await expectSelectedTab(screen, 'Details');
	});

	it('should not switch tabs when switching to a regular element', async ({worker}) => {
		worker.use(...selectionHandlers);
		const screen = await renderSelectionShell({}, {search: '?elementId=call_1'});
		const taskItem = screen.getByRole('treeitem', {name: /Task 1/});
		await expect.element(taskItem).toBeVisible();

		await userEvent.click(taskItem);

		await expectSelectedTab(screen, 'Variables');
	});

	it('should open the details tab on mobile when switching to a call activity', async ({worker}) => {
		worker.use(...selectionHandlers);
		const screen = await renderSelectionShell({isDesktop: false}, {tab: 'history', search: '?elementId=task_1'});
		const callActivityItem = screen.getByRole('treeitem', {name: /Call activity/});
		await expect.element(callActivityItem).toBeVisible();

		await userEvent.click(callActivityItem);

		await expectSelectedTab(screen, 'Details');
	});

	it('should not switch tabs in modification mode', async ({worker}) => {
		worker.use(...selectionHandlers);
		const screen = await renderSelectionShell({hasIncident: true, isModificationModeEnabled: true});
		const taskItem = screen.getByRole('treeitem', {name: /Task 1/});
		await expect.element(taskItem).toBeVisible();

		await userEvent.click(taskItem);

		await expectSelectedTab(screen, 'Variables');
	});
});

describe('<ProcessInstanceWithVisibleTabs /> (design system)', () => {
	it.beforeEach(({worker}) => {
		worker.use(mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(DIAGRAM_XML)}));
	});

	it('should hide the incidents tab once the process instance has no incidents anymore', async ({worker}) => {
		worker.use(
			noWaitStates,
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident()],
						page: {totalItems: 3, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
		const screen = await renderWithRouter(ProcessInstanceWithResolvableIncidents, {
			path: '/operate/processes/$processInstanceId',
			initialEntry: `/operate/processes/${PROCESS_INSTANCE_ID}`,
		});
		await expect.element(screen.getByRole('tab', {name: 'Incidents 3'})).toBeVisible();

		await screen.getByRole('button', {name: 'Resolve incidents'}).click();

		await expect.element(screen.getByRole('tab', {name: /^Incidents/})).not.toBeInTheDocument();
	});

	it('should hide the incidents and details tabs when there is no incident, no selection, and no process-level wait state', async ({
		worker,
	}) => {
		worker.use(noWaitStates);
		const screen = await renderShell({});

		await expect.element(screen.getByRole('tab', {name: 'Variables'})).toBeVisible();
		await expect.element(screen.getByRole('tab', {name: 'Listeners'})).toBeVisible();
		await expect.element(screen.getByRole('tab', {name: 'Incidents'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('tab', {name: 'Details'})).not.toBeInTheDocument();
	});

	it('should show the incidents tab when the process instance has incidents', async ({worker}) => {
		worker.use(
			noWaitStates,
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident()],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
		const screen = await renderShell({hasIncident: true});

		await expect.element(screen.getByRole('tab', {name: 'Incidents 2'})).toBeVisible();
		await expect.element(screen.getByRole('tab', {name: 'Details'})).not.toBeInTheDocument();
	});

	it('should hide the incidents tab when the selected element has no incidents', async ({worker}) => {
		worker.use(
			noWaitStates,
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryElementInstancesResponse([createElementInstance({elementId: 'task'})]),
				),
			}),
			mockQueryElementInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [],
						page: {totalItems: 0, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [],
						page: {totalItems: 0, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
		const screen = await renderShell({hasIncident: true, search: {elementId: 'task'}});

		await expect.element(screen.getByRole('tab', {name: 'Details'})).toBeVisible();
		await expect.element(screen.getByRole('tab', {name: 'Incidents'})).not.toBeInTheDocument();
	});

	it('should keep the incidents tab for a selected element whose incident is in a child instance', async ({worker}) => {
		worker.use(
			noWaitStates,
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryElementInstancesResponse([createElementInstance({elementId: 'task', hasIncident: true})]),
				),
			}),
			mockQueryElementInstanceIncidentsEndpoint({
				once: true,
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident()],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryElementInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [],
						page: {totalItems: 0, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident()],
						page: {totalItems: 5, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
		const screen = await renderShell({activeTab: 'incidents', hasIncident: true, search: {elementId: 'task'}});

		await expect.element(screen.getByRole('tab', {name: 'Incidents 2', exact: true})).toBeVisible();
		await expect
			.element(screen.getByRole('tab', {name: 'Incidents 2', exact: true}), {timeout: 7000})
			.not.toBeInTheDocument();
		await expect.element(screen.getByRole('tab', {name: 'Incidents'})).toBeVisible();
		await expect.element(screen.getByRole('tab', {name: 'Details'})).toBeVisible();
		await expect.element(screen.getByText('Tab content')).toBeVisible();
	});

	it('should show the selected element incident count in the incidents tab label', async ({worker}) => {
		worker.use(
			noWaitStates,
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryElementInstancesResponse([createElementInstance({elementId: 'task', hasIncident: true})]),
				),
			}),
			mockQueryElementInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident()],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createIncident()],
						page: {totalItems: 5, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);
		const screen = await renderShell({hasIncident: true, search: {elementId: 'task'}});

		await expect.element(screen.getByRole('tab', {name: 'Incidents 2', exact: true})).toBeVisible();
	});

	it('should redirect a hidden incidents tab to variables without rendering its content', async ({worker}) => {
		worker.use(noWaitStates);
		const screen = await renderShell({activeTab: 'incidents'});

		await expect
			.poll(() => screen.router.state.location.pathname)
			.toBe(`/operate/processes/${PROCESS_INSTANCE_ID}/variables`);
		await expect.element(screen.getByText('Tab content')).not.toBeInTheDocument();
	});

	it('should redirect the history tab to variables when the wait-state statistics request fails', async ({worker}) => {
		worker.use(
			mockGetProcessInstanceWaitStateStatisticsEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const screen = await renderShell({activeTab: 'history'});

		await expect
			.poll(() => screen.router.state.location.pathname)
			.toBe(`/operate/processes/${PROCESS_INSTANCE_ID}/variables`);
	});
});
