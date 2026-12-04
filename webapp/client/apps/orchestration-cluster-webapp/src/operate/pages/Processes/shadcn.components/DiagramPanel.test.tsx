/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, vi} from 'vitest';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createProcessDefinitionStatistic,
	createGetProcessDefinitionStatisticsResponse,
} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import type {VariableCondition} from '../VariablesFilter/variableConditions';
import {processesSearchSchema} from '../processesFilter';
import {DiagramPanel} from './DiagramPanel';

type RenderProps = Omit<React.ComponentProps<typeof DiagramPanel>, 'search' | 'onElementSelection'> & {
	search?: Record<string, unknown>;
	variable?: VariableCondition[];
	onElementSelection?: (elementId?: string) => void;
};

function renderDiagramPanel({search = {}, variable, onElementSelection = vi.fn(), ...props}: RenderProps) {
	return renderWithRouter(
		() => (
			<DiagramPanel
				{...props}
				search={{...processesSearchSchema.parse({active: true, incidents: true, ...search}), variable}}
				onElementSelection={onElementSelection}
			/>
		),
		{path: '/operate/processes'},
	);
}

const BPMN_XML = `<?xml version="1.0" encoding="UTF-8"?>
<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" id="Definitions_1" targetNamespace="http://bpmn.io/schema/bpmn">
  <bpmn:process id="Process_1" isExecutable="false">
    <bpmn:startEvent id="startEvent_1" />
    <bpmn:endEvent id="endEvent_1" />
  </bpmn:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_1">
    <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="Process_1">
      <bpmndi:BPMNShape id="startEvent_1_di" bpmnElement="startEvent_1">
        <dc:Bounds x="152" y="82" width="36" height="36" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="endEvent_1_di" bpmnElement="endEvent_1">
        <dc:Bounds x="302" y="82" width="36" height="36" />
      </bpmndi:BPMNShape>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn:definitions>`;

const BPMN_XML_WITH_SUBPROCESS = `<?xml version="1.0" encoding="UTF-8"?>
<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" id="Definitions_1" targetNamespace="http://bpmn.io/schema/bpmn">
  <bpmn:process id="Process_1" isExecutable="false">
    <bpmn:subProcess id="subProcess_1">
      <bpmn:task id="innerTask_1" />
    </bpmn:subProcess>
  </bpmn:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_1">
    <bpmndi:BPMNPlane id="BPMNPlane_1" bpmnElement="Process_1">
      <bpmndi:BPMNShape id="subProcess_1_di" bpmnElement="subProcess_1">
        <dc:Bounds x="152" y="82" width="200" height="150" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="innerTask_1_di" bpmnElement="innerTask_1">
        <dc:Bounds x="200" y="120" width="100" height="80" />
      </bpmndi:BPMNShape>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn:definitions>`;

const DEFINITION = createProcessDefinition({processDefinitionKey: '2251799813685279'});
const PROCESS_OPERATIONS_HANDLERS = [
	mockQueryProcessDefinitionsEndpoint({successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse())}),
	mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
];

describe('<DiagramPanel /> (design system)', () => {
	it('shows an empty message when no process is selected', async () => {
		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'no-match'},
		});

		await expect.element(screen.getByText('Select a process')).toBeVisible();
	});

	it('shows an empty message when multiple versions are selected', async () => {
		const screen = await renderDiagramPanel({
			processDefinitionSelection: {
				kind: 'all-versions',
				definition: {name: 'Order Process', processDefinitionId: 'order-process'},
			},
		});

		await expect
			.element(screen.getByText('There is more than one version selected for process "Order Process"'))
			.toBeVisible();
	});

	it('should not show a diagram when multiple tenants share the selected definition', async () => {
		const screen = await renderDiagramPanel({
			processDefinitionSelection: {
				kind: 'multiple-tenants',
				definition: {name: 'Order Process', processDefinitionId: 'order-process'},
			},
		});

		await expect.element(screen.getByText('Process "Order Process" exists in more than one tenant')).toBeVisible();
	});

	it('renders the diagram and a statistics overlay for a single selected version', async ({worker}) => {
		worker.use(
			...PROCESS_OPERATIONS_HANDLERS,
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createGetProcessDefinitionStatisticsResponse([
						createProcessDefinitionStatistic({elementId: 'startEvent_1', active: 3}),
					]),
				),
			}),
		);

		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'single-version', definition: DEFINITION},
		});

		await expect.element(screen.getByTestId('state-overlay-startEvent_1-active')).toHaveTextContent('3');
	});

	it('should offer the BPMN XML download for a single selected version', async ({worker}) => {
		worker.use(
			...PROCESS_OPERATIONS_HANDLERS,
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'single-version', definition: DEFINITION},
		});

		await expect.element(screen.getByRole('button', {name: 'Download XML'})).toBeVisible();
	});

	it('should count the instances the list filters select, including variables and business ID', async ({worker}) => {
		worker.use(
			...PROCESS_OPERATIONS_HANDLERS,
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				schema: z.object({
					filter: z
						.object({
							$or: z.tuple([
								z.object({state: z.object({$eq: z.literal('ACTIVE')}), hasIncident: z.literal(false)}).strict(),
								z.object({hasIncident: z.literal(true)}).strict(),
							]),
							tenantId: z.object({$eq: z.literal('tenant-A')}).strict(),
							businessId: z.object({$eq: z.literal('order-1')}).strict(),
							startDate: z.object({$gt: z.literal('2021-02-21T20:00:00.000Z')}).strict(),
							variables: z.tuple([
								z.object({name: z.literal('status'), value: z.object({$eq: z.literal('"open"')}).strict()}).strict(),
							]),
						})
						.strict(),
				}),
				successResponse: HttpResponse.json(
					createGetProcessDefinitionStatisticsResponse([
						createProcessDefinitionStatistic({elementId: 'startEvent_1', active: 3}),
					]),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'single-version', definition: DEFINITION},
			search: {
				tenantId: 'tenant-A',
				businessId: 'eq_order-1',
				startDateFrom: '2021-02-21T20:00:00Z',
			},
			variable: [{name: 'status', operator: 'equals', value: '"open"'}],
		});

		await expect.element(screen.getByTestId('state-overlay-startEvent_1-active')).toHaveTextContent('3');
	});

	it('should show an empty state when the selected definition has no XML', async ({worker}) => {
		worker.use(
			...PROCESS_OPERATIONS_HANDLERS,
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'single-version', definition: DEFINITION},
		});

		await expect.element(screen.getByText('No diagram available for this process')).toBeVisible();
		await expect.element(screen.getByText("Couldn't fetch data")).not.toBeInTheDocument();
	});

	it('should show an error when the diagram XML cannot be rendered', async ({worker}) => {
		worker.use(
			...PROCESS_OPERATIONS_HANDLERS,
			mockGetProcessDefinitionXmlEndpoint({
				successResponse: HttpResponse.text(
					BPMN_XML.slice(0, BPMN_XML.indexOf('<bpmndi:BPMNDiagram')) + '</bpmn:definitions>',
				),
			}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'single-version', definition: DEFINITION},
		});

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('shows an incidents badge on a subprocess containing an element with an incident', async ({worker}) => {
		worker.use(
			...PROCESS_OPERATIONS_HANDLERS,
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML_WITH_SUBPROCESS)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createGetProcessDefinitionStatisticsResponse([
						createProcessDefinitionStatistic({elementId: 'innerTask_1', incidents: 1}),
					]),
				),
			}),
		);

		const screen = await renderDiagramPanel({
			processDefinitionSelection: {kind: 'single-version', definition: DEFINITION},
		});

		// bpmn-js positions overlays via zero-size anchor divs in this test environment, so the
		// rendered content never reports a non-zero bounding box - assert presence, not visibility.
		await expect.element(screen.getByTestId('state-overlay-innerTask_1-incidents')).toBeInTheDocument();
		await expect.element(screen.getByTestId('state-overlay-subProcess_1-incidents')).toBeInTheDocument();
	});
});
