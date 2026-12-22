/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {render} from 'vitest-browser-react';
import type {AgentInstanceMessageContent, AgentInstanceToolCall} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {createDocumentContent} from '#/shared-test-modules/api-mocks/documents';
import {ToolResultMessage} from './ToolResultMessage';

vi.mock('#/operate/shared/Editors/LazyMonacoEditor', () => import('#/shared-test-modules/lazy-monaco-editor'));

const TOOL_CALL: AgentInstanceToolCall = {
	toolCallId: 'call-1',
	toolName: 'getWeather',
	elementId: null,
	arguments: {city: 'Berlin'},
};

function renderToolResult({
	content,
	toolCalls = [TOOL_CALL],
}: {
	content: AgentInstanceMessageContent[];
	toolCalls?: AgentInstanceToolCall[];
}) {
	return render(
		<ToolResultMessage
			availableTools={[{name: 'getWeather', description: 'Returns the current weather', elementId: null}]}
			toolCalls={toolCalls}
			content={content}
		/>,
	);
}

describe('<ToolResultMessage />', () => {
	it('should render nothing without tool call information', async () => {
		const screen = await renderToolResult({content: [{contentType: 'TEXT', text: 'Sunny'}], toolCalls: []});

		await expect.element(screen.getByRole('article', {name: /Result for/})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Expand'})).not.toBeInTheDocument();
	});

	it.for([
		['text', [{contentType: 'TEXT', text: 'Sunny, 24°C'}], 'Sunny, 24°C'],
		['object', [{contentType: 'OBJECT', object: {temperature: 24, unit: 'C'}}], '{"temperature":24,"unit":"C"}'],
		['empty', [], 'The tool call did not return content.'],
	] as const)('should render a single-line preview for %s results', async ([, content, preview]) => {
		const screen = await renderToolResult({content: [...content]});

		const result = screen.getByRole('article', {name: 'Result for "getWeather" tool call'});
		await expect.element(result).toHaveTextContent(`getWeather${preview}`);
		await expect.element(result.getByRole('button', {name: 'Expand'})).toBeVisible();
	});

	it('should keep a long preview within a narrow card', async () => {
		const screen = await render(
			<div style={{width: '240px'}}>
				<ToolResultMessage
					availableTools={[]}
					toolCalls={[TOOL_CALL]}
					content={[{contentType: 'TEXT', text: 'Sunny '.repeat(60)}]}
				/>
			</div>,
		);

		const card = await screen.getByRole('article', {name: 'Result for "getWeather" tool call'}).findElement();
		const preview = await screen.getByText(/^Sunny/).findElement();

		// Ellipsis is a layout effect that has no role, text or state, so the test compares the boxes.
		expect(preview.getBoundingClientRect().right).toBeLessThanOrEqual(card.getBoundingClientRect().right);
	});

	it('should render document chips without an empty-result fallback', async () => {
		const screen = await renderToolResult({
			content: [createDocumentContent({metadata: {fileName: 'forecast.pdf'}})],
		});

		const result = screen.getByRole('article', {name: 'Result for "getWeather" tool call'});
		await expect.element(result.getByRole('group', {name: 'forecast.pdf'})).toBeVisible();
		await expect.element(screen.getByRole('list', {name: 'Documents'})).not.toBeInTheDocument();
		await expect.element(screen.getByText('The tool call did not return content.')).not.toBeInTheDocument();
	});

	it('should render the blocks of the result in their order, one preview line per text or JSON block', async () => {
		const screen = await renderToolResult({
			content: [
				{contentType: 'TEXT', text: 'Sunny, 24°C'},
				createDocumentContent({metadata: {fileName: 'forecast.pdf'}}),
				{contentType: 'OBJECT', object: {wind: 'low'}},
				createDocumentContent({delivery: 'REFERENCE', metadata: {fileName: 'map.png'}}),
			],
		});

		const result = screen.getByRole('article', {name: 'Result for "getWeather" tool call'});
		await expect.element(result).toMatchTextContent(/^getWeatherSunny, 24°Cforecast\.pdf.*{"wind":"low"}map\.png/);
		await expect.element(result.getByRole('img', {name: 'Content sent'})).toBeVisible();
		await expect.element(result.getByRole('img', {name: 'Metadata only'})).toBeVisible();
	});

	it('should open the tool call details with input and output', async () => {
		const screen = await renderToolResult({content: [{contentType: 'TEXT', text: 'Sunny'}]});

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));

		const dialog = screen.getByRole('dialog', {name: 'Tool call: getWeather'});
		await expect.element(dialog.getByText('Returns the current weather')).toBeVisible();
		await expect
			.element(dialog.getByRole('region', {name: 'Input'}).getByRole('textbox', {name: 'Value'}))
			.toBeInTheDocument();
		await expect
			.element(dialog.getByRole('region', {name: 'Output'}).getByRole('textbox', {name: 'Value'}))
			.toBeInTheDocument();

		await userEvent.click(dialog.getByRole('button', {name: 'Close'}));
		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Expand'})).toHaveFocus();
	});

	it('should show several text and JSON blocks as a JSON array in the Output without the documents', async () => {
		const screen = await renderToolResult({
			content: [
				{contentType: 'TEXT', text: 'Sunny'},
				createDocumentContent({metadata: {fileName: 'forecast.pdf'}}),
				{contentType: 'OBJECT', object: {wind: 'low'}},
			],
		});

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));

		const output = screen.getByRole('dialog', {name: 'Tool call: getWeather'}).getByRole('region', {name: 'Output'});
		await expect
			.element(output.getByRole('textbox', {name: 'Value'}))
			.toHaveValue('[\n  "Sunny",\n  {\n    "wind": "low"\n  }\n]');
		await expect.element(output.getByText('forecast.pdf')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('dialog').getByRole('group', {name: 'forecast.pdf'})).not.toBeInTheDocument();
	});

	it('should show that a result with only documents has no text content in the Output', async () => {
		const screen = await renderToolResult({
			content: [createDocumentContent({metadata: {fileName: 'forecast.pdf'}})],
		});

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));

		await expect
			.element(screen.getByRole('dialog', {name: 'Tool call: getWeather'}).getByRole('region', {name: 'Output'}))
			.toHaveTextContent('OutputNo text content.');
	});

	it('should show hints for missing input and output in the tool call details', async () => {
		const screen = await renderToolResult({content: [], toolCalls: [{...TOOL_CALL, arguments: null}]});

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));

		const dialog = screen.getByRole('dialog', {name: 'Tool call: getWeather'});
		await expect
			.element(dialog.getByRole('region', {name: 'Input'}))
			.toHaveTextContent('InputTool called without input arguments.');
		await expect
			.element(dialog.getByRole('region', {name: 'Output'}))
			.toHaveTextContent('OutputThe tool call did not return content.');
	});

	it('should hide the JSON block of a document handle in the preview and keep the card Expand', async () => {
		const handle = {type: 'camunda.agenticai.documentHandle', id: 'doc_0123456789ab'};
		const fullHandle = {...handle, fileName: 'forecast.pdf', contentType: 'application/pdf', size: 123};
		const screen = await renderToolResult({
			content: [
				{contentType: 'OBJECT', object: fullHandle},
				createDocumentContent({handle, metadata: {fileName: 'forecast.pdf'}}),
				{contentType: 'OBJECT', object: {wind: 'low'}},
			],
		});

		const result = screen.getByRole('article', {name: 'Result for "getWeather" tool call'});
		await expect.element(result.getByText('doc_0123456789ab', {exact: false})).not.toBeInTheDocument();
		await expect.element(result.getByRole('group', {name: 'forecast.pdf'})).toBeVisible();
		await expect.element(result.getByText('{"wind":"low"}')).toBeVisible();
		await expect.element(result.getByRole('button', {name: 'Expand forecast.pdf'})).not.toBeInTheDocument();
		await expect.element(result.getByRole('button', {name: 'Expand', exact: true})).toBeVisible();

		await userEvent.click(result.getByRole('button', {name: 'Expand', exact: true}));

		await expect
			.element(
				screen.getByRole('dialog', {name: 'Tool call: getWeather'}).getByText('doc_0123456789ab', {exact: false}),
			)
			.toBeInTheDocument();
	});

	it('should keep a JSON block with more than the handle in the preview', async () => {
		const handle = {type: 'camunda.agenticai.documentHandle', id: 'doc_0123456789ab'};
		const screen = await renderToolResult({
			content: [
				{contentType: 'OBJECT', object: {status: 'ok', attachment: handle}},
				createDocumentContent({handle, metadata: {fileName: 'forecast.pdf'}}),
			],
		});

		await expect
			.element(
				screen
					.getByRole('article', {name: 'Result for "getWeather" tool call'})
					.getByText(
						'{"status":"ok","attachment":{"type":"camunda.agenticai.documentHandle","id":"doc_0123456789ab"}}',
					),
			)
			.toBeVisible();
	});
});
