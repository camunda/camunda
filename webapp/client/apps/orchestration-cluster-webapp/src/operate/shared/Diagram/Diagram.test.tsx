/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {render} from 'vitest-browser-react';
import {describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {useContext} from 'react';
import {createPortal} from 'react-dom';
import {Diagram} from './index';
import {DiagramOverlayContext} from './DiagramOverlayContext';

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

const OVERLAY_TYPE = 'testOverlayType';

function OverlayPortals() {
	const overlays = useContext(DiagramOverlayContext);
	return overlays.map(({container, payload, elementId}) =>
		createPortal(<div>{String(payload)}</div>, container, elementId),
	);
}

function OverlayCount() {
	const overlays = useContext(DiagramOverlayContext);
	return <span data-testid="overlay-count">{overlays.length}</span>;
}

function SelectedElementOverlay({selectedElementRef}: {selectedElementRef?: SVGElement}) {
	return <span>{`Overlay for ${selectedElementRef?.getAttribute('data-element-id')}`}</span>;
}

const FLOW_XML = `<?xml version="1.0" encoding="UTF-8"?>
<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:bpmndi="http://www.omg.org/spec/BPMN/20100524/DI" xmlns:dc="http://www.omg.org/spec/DD/20100524/DC" xmlns:di="http://www.omg.org/spec/DD/20100524/DI" id="Definitions_3" targetNamespace="http://bpmn.io/schema/bpmn">
  <bpmn:process id="Process_3" isExecutable="false">
    <bpmn:startEvent id="startEvent_1" />
    <bpmn:task id="task_1" />
    <bpmn:endEvent id="endEvent_1" />
    <bpmn:sequenceFlow id="flow_1" sourceRef="startEvent_1" targetRef="task_1" />
    <bpmn:sequenceFlow id="flow_2" sourceRef="task_1" targetRef="endEvent_1" />
  </bpmn:process>
  <bpmndi:BPMNDiagram id="BPMNDiagram_3">
    <bpmndi:BPMNPlane id="BPMNPlane_3" bpmnElement="Process_3">
      <bpmndi:BPMNShape id="startEvent_1_di" bpmnElement="startEvent_1">
        <dc:Bounds x="152" y="82" width="36" height="36" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="task_1_di" bpmnElement="task_1">
        <dc:Bounds x="250" y="60" width="100" height="80" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNShape id="endEvent_1_di" bpmnElement="endEvent_1">
        <dc:Bounds x="412" y="82" width="36" height="36" />
      </bpmndi:BPMNShape>
      <bpmndi:BPMNEdge id="flow_1_di" bpmnElement="flow_1">
        <di:waypoint x="188" y="100" />
        <di:waypoint x="250" y="100" />
      </bpmndi:BPMNEdge>
      <bpmndi:BPMNEdge id="flow_2_di" bpmnElement="flow_2">
        <di:waypoint x="350" y="100" />
        <di:waypoint x="412" y="100" />
      </bpmndi:BPMNEdge>
    </bpmndi:BPMNPlane>
  </bpmndi:BPMNDiagram>
</bpmn:definitions>`;

describe('<Diagram />', () => {
	it('should render diagram controls after XML import', async () => {
		const screen = await render(<Diagram xml={BPMN_XML} />);

		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Zoom in diagram'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Zoom out diagram'})).toBeVisible();
	});

	it('should hide BPMN branding after XML import', async () => {
		const screen = await render(<Diagram xml={BPMN_XML} />);

		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();
		await expect.element(screen.getByTitle('Powered by bpmn.io')).toBeInTheDocument();
		await expect.element(screen.getByTitle('Powered by bpmn.io')).not.toBeVisible();
	});

	it('should call onElementSelection when a selectable element is clicked', async () => {
		const onElementSelection = vi.fn();
		const screen = await render(
			<Diagram xml={BPMN_XML} selectableElements={['startEvent_1']} onElementSelection={onElementSelection} />,
		);

		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();

		const element = document.querySelector<SVGElement>('[data-element-id="startEvent_1"]');
		await userEvent.click(element!);

		expect(onElementSelection).toHaveBeenCalledWith('startEvent_1', false);
	});

	it('should render the selected element overlay for the selected element', async () => {
		const screen = await render(
			<Diagram
				xml={BPMN_XML}
				selectableElements={['startEvent_1', 'endEvent_1']}
				selectedElementIds={['endEvent_1']}
				selectedElementOverlay={<SelectedElementOverlay />}
			/>,
		);

		await expect.element(screen.getByText('Overlay for endEvent_1')).toBeVisible();
	});

	it('should outline a programmatically selected element', async () => {
		const screen = await render(
			<Diagram
				xml={BPMN_XML}
				selectableElements={['startEvent_1', 'endEvent_1']}
				selectedElementIds={['endEvent_1']}
			/>,
		);

		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();
		await expect.poll(() => document.querySelector('[data-element-id="endEvent_1"] .djs-outline')).not.toBeNull();
	});

	it('should expose overlay containers via DiagramOverlayContext', async () => {
		const screen = await render(
			<Diagram
				xml={BPMN_XML}
				overlaysData={[
					{
						payload: 'example overlay content',
						type: OVERLAY_TYPE,
						elementId: 'startEvent_1',
						position: {top: 0, left: 0},
					},
				]}
			>
				<OverlayPortals />
			</Diagram>,
		);

		await expect.element(screen.getByText('example overlay content')).toBeVisible();
	});

	it('should expose multiple overlays on different elements via DiagramOverlayContext', async () => {
		const screen = await render(
			<Diagram
				xml={BPMN_XML}
				overlaysData={[
					{
						payload: 'start overlay',
						type: OVERLAY_TYPE,
						elementId: 'startEvent_1',
						position: {top: 0, left: 0},
					},
					{
						payload: 'end overlay',
						type: OVERLAY_TYPE,
						elementId: 'endEvent_1',
						position: {top: 0, left: 0},
					},
				]}
			>
				<OverlayPortals />
			</Diagram>,
		);

		await expect.element(screen.getByText('start overlay')).toBeVisible();
		await expect.element(screen.getByText('end overlay')).toBeVisible();
	});

	it('should not create overlay entries for non-existent elements', async () => {
		const screen = await render(
			<Diagram
				xml={BPMN_XML}
				overlaysData={[
					{
						payload: 'ghost overlay',
						type: OVERLAY_TYPE,
						elementId: 'nonExistentElement',
						position: {top: 0, left: 0},
					},
				]}
			>
				<OverlayCount />
			</Diagram>,
		);

		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();
		await expect.element(screen.getByTestId('overlay-count')).toHaveTextContent('0');
	});

	it('should toggle minimap button label when shown and hidden', async () => {
		await render(
			<div style={{height: '400px', width: '800px'}}>
				<Diagram xml={BPMN_XML} />
			</div>,
		);

		await expect.element(document.querySelector<HTMLElement>('[aria-label="Show minimap"]')).toBeVisible();

		await userEvent.click(document.querySelector<HTMLElement>('[aria-label="Show minimap"]')!);

		await expect.element(document.querySelector<HTMLElement>('[aria-label="Hide minimap"]')).toBeVisible();

		await userEvent.click(document.querySelector<HTMLElement>('[aria-label="Hide minimap"]')!);

		await expect.element(document.querySelector<HTMLElement>('[aria-label="Show minimap"]')).toBeVisible();
	});

	it('should keep the minimap open when history preview rerenders without an XML change', async () => {
		const screen = await render(
			<div style={{height: '400px', width: '800px'}}>
				<Diagram
					xml={BPMN_XML}
					selectableElements={['startEvent_1', 'endEvent_1']}
					selectedElementIds={['startEvent_1']}
					historyPreviewElementId={null}
				/>
			</div>,
		);

		await userEvent.click(document.querySelector<HTMLElement>('[aria-label="Show minimap"]')!);
		await expect.element(document.querySelector<HTMLElement>('[aria-label="Hide minimap"]')).toBeVisible();

		await screen.rerender(
			<div style={{height: '400px', width: '800px'}}>
				<Diagram
					xml={BPMN_XML}
					selectableElements={['startEvent_1', 'endEvent_1']}
					selectedElementIds={['startEvent_1']}
					historyPreviewElementId="endEvent_1"
				/>
			</div>,
		);

		await expect.element(document.querySelector<HTMLElement>('[aria-label="Hide minimap"]')).toBeVisible();
	});

	it('should call onElementDoubleClick for elements with custom classes', async () => {
		const onElementDoubleClick = vi.fn();
		const screen = await render(
			<Diagram
				xml={BPMN_XML}
				customElementClasses={[['startEvent_1', 'my-class']]}
				onElementDoubleClick={onElementDoubleClick}
			/>,
		);

		await expect.element(screen.getByRole('button', {name: 'Reset diagram zoom'})).toBeVisible();

		const element = document.querySelector<SVGElement>('[data-element-id="startEvent_1"]');
		await userEvent.dblClick(element!);

		expect(onElementDoubleClick).toHaveBeenCalledWith('startEvent_1');
	});

	it('should keep the color of sequence flows that are no longer highlighted', async () => {
		const flowStroke = (id: string) =>
			getComputedStyle(document.querySelector(`[data-element-id="${id}"] path`)!).stroke;
		const highlight = 'rgb(255, 0, 0)';
		const renderDiagram = (highlightedSequenceFlows: string[]) => (
			<div style={{'--cds-background-brand': highlight} as React.CSSProperties}>
				<Diagram xml={FLOW_XML} selectedElementIds={['flow_1']} highlightedSequenceFlows={highlightedSequenceFlows} />
			</div>
		);
		const screen = await render(renderDiagram(['flow_1']));
		await expect.poll(() => flowStroke('flow_1')).toBe(highlight);

		await screen.rerender(renderDiagram(['flow_2']));

		await expect.poll(() => flowStroke('flow_2')).toBe(highlight);
		expect(flowStroke('flow_1')).toBe(highlight);
	});
});
