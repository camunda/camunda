/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeAll, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup, render} from 'vitest-browser-react';
import {editor} from 'monaco-editor';
import type {AgentInstanceMessageContent, AgentInstanceToolCall} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {preloadMonaco} from '#/vitest-modules/preload-monaco';
import {createDocumentContent, createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {collectDocumentHandles} from '../documentHandles';
import {ConversationMessage} from './ConversationMessage';
import {DocumentMarkEditor} from './DocumentMarkEditor';
import {ToolResultModal} from './ToolResultModal';

const HANDLE = {type: 'drive', id: 'file-1'};
const INPUT_DIALOG = 'Input document';

type DocumentOptions = {fileName?: string; size?: number | null};

function createContent({
	fileName = 'forecast.pdf',
	object = {result: HANDLE},
	delivery = 'REFERENCE',
	size = 1536,
}: DocumentOptions & {object?: unknown; delivery?: string} = {}): AgentInstanceMessageContent[] {
	return [
		{contentType: 'OBJECT', object},
		createDocumentContent({
			delivery,
			handle: HANDLE,
			metadata: {fileName, contentType: 'application/pdf', size: size ?? undefined},
		}),
	];
}

function createArgumentDocuments({fileName = 'forecast.pdf', size = 1536}: DocumentOptions = {}): NonNullable<
	AgentInstanceToolCall['argumentDocuments']
> {
	return [
		{
			handle: HANDLE,
			documentReference: createDocumentReference({
				metadata: {fileName, contentType: 'application/pdf', size: size ?? undefined},
			}),
		},
	];
}

function renderToolResultModal({
	input = {file: HANDLE},
	document = {},
	argumentDocuments = createArgumentDocuments(document),
	content = createContent(document),
}: {
	input?: Record<string, unknown> | null;
	document?: DocumentOptions;
	argumentDocuments?: AgentInstanceToolCall['argumentDocuments'];
	content?: AgentInstanceMessageContent[];
} = {}) {
	return render(
		<ToolResultModal
			toolName="getWeather"
			description={null}
			input={input}
			argumentDocuments={argumentDocuments}
			content={content}
			onClose={vi.fn()}
		/>,
	);
}

// Monaco keeps its text in a model that the DOM does not show in full, so the tests read the model.
function getEditorValues() {
	return editor.getModels().map((model) => model.getValue());
}

// The hover of Monaco is a popup that has no role, so the tests read its text from the DOM.
function getHoverText() {
	return [...document.querySelectorAll('.monaco-hover')].map((hover) => hover.textContent).join('\n');
}

describe('document handle marks', () => {
	beforeAll(preloadMonaco, 120_000);

	afterEach(async () => {
		await cleanup();
	});

	it('should mark the handle object in the input and in the output of a tool call', async () => {
		const screen = await renderToolResultModal();

		await expect.element(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf')).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Output'}).getByText('forecast.pdf')).toBeVisible();
	});

	it('should mark the handle in the input by the argument documents of the tool call, not by the blocks of the item', async () => {
		const screen = await renderToolResultModal({
			content: [{contentType: 'OBJECT', object: {result: HANDLE}}],
		});

		await expect.element(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf')).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Output'}).getByRole('textbox')).toBeVisible();
		await expect
			.element(screen.getByRole('region', {name: 'Output'}).getByText('forecast.pdf'))
			.not.toBeInTheDocument();
	});

	it('should mark the handle in the output by the document blocks of the item, not by the argument documents', async () => {
		const screen = await renderToolResultModal({argumentDocuments: []});

		await expect.element(screen.getByRole('region', {name: 'Output'}).getByText('forecast.pdf')).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Input'}).getByRole('textbox')).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf')).not.toBeInTheDocument();
	});

	it('should mark every object with the handle', async () => {
		const screen = await renderToolResultModal({input: {first: HANDLE, nested: [{second: {...HANDLE, extra: true}}]}});

		await expect.element(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf')).toHaveLength(2);
	});

	it('should not mark an object with the id of the handle and another type', async () => {
		const screen = await renderToolResultModal({
			input: {same: {type: 'other', id: HANDLE.id}, file: HANDLE},
			content: createContent({object: {same: {type: 'other', id: HANDLE.id}}}),
		});

		const input = screen.getByRole('region', {name: 'Input'});
		await expect.element(input.getByText('forecast.pdf')).toBeVisible();
		await expect.element(input.getByText('forecast.pdf')).toHaveLength(1);
		await expect
			.element(screen.getByRole('region', {name: 'Output'}).getByText('forecast.pdf'))
			.not.toBeInTheDocument();
	});

	it('should not mark an object when neither the item nor the tool call has a document for the handle', async () => {
		const screen = await renderToolResultModal({
			argumentDocuments: [],
			content: [{contentType: 'OBJECT', object: {result: HANDLE}}],
		});

		await expect.element(screen.getByRole('region', {name: 'Output'}).getByRole('textbox')).toBeVisible();
		await expect.element(screen.getByText('forecast.pdf')).not.toBeInTheDocument();
	});

	it('should not change the text of the editors', async () => {
		const input = {file: HANDLE};
		const content = createContent();
		const screen = await renderToolResultModal({input, content});

		await expect.element(screen.getByRole('region', {name: 'Output'}).getByText('forecast.pdf')).toBeVisible();

		expect(getEditorValues()).toEqual([JSON.stringify(input, null, 2), JSON.stringify({result: HANDLE}, null, 2)]);
		for (const model of editor.getModels()) {
			expect(model.getValue()).not.toContain('forecast.pdf');
		}
	});

	it('should mark a document that is the input and the output in both editors', async () => {
		const screen = await renderToolResultModal({
			input: {file: HANDLE},
			document: {fileName: 'both.pdf'},
			content: createContent({fileName: 'both.pdf', object: {file: HANDLE}}),
		});

		await expect.element(screen.getByRole('region', {name: 'Input'}).getByText('both.pdf')).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Output'}).getByText('both.pdf')).toBeVisible();
	});

	it('should show the file name, the size and type, and the hint on hover', async () => {
		const screen = await renderToolResultModal();

		await userEvent.hover(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf'));

		await expect
			.poll(getHoverText)
			.toMatch(/forecast\.pdf\s*1\.5 KiB · application\/pdf\s*Click to preview or download/);
	});

	it('should leave out the size on hover when the document has none', async () => {
		const screen = await renderToolResultModal({document: {size: null}});

		await userEvent.hover(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf'));

		await expect.poll(getHoverText).toMatch(/forecast\.pdf\s*application\/pdf\s*Click to preview or download/);
	});

	it('should open the document dialog on a click on the mark', async () => {
		const screen = await renderToolResultModal();

		await userEvent.click(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf'));

		const dialog = screen.getByRole('dialog', {name: INPUT_DIALOG});
		await expect.element(dialog.getByRole('listitem', {name: 'forecast.pdf'})).toMatchTextContent('1.5 KiB');
		await expect.element(dialog.getByRole('listitem')).toHaveLength(1);
		await expect.element(dialog.getByRole('button', {name: 'Preview document for forecast.pdf'})).toBeVisible();
		await expect.element(dialog.getByRole('link', {name: 'Download document for forecast.pdf'})).toBeVisible();

		await userEvent.click(dialog.getByRole('button', {name: 'Close'}));
		await expect.element(screen.getByRole('dialog', {name: INPUT_DIALOG})).not.toBeInTheDocument();
	});

	it('should open the document dialog on Enter on the line of the mark', async () => {
		const screen = await renderToolResultModal();

		await userEvent.click(screen.getByRole('region', {name: 'Output'}).getByText('"result"'));
		await userEvent.keyboard('{Enter}');

		const dialog = screen.getByRole('dialog', {name: 'Output document'});
		await expect.element(dialog.getByRole('listitem', {name: 'forecast.pdf'})).toBeVisible();
		expect(getEditorValues()).toEqual([
			JSON.stringify({file: HANDLE}, null, 2),
			JSON.stringify({result: HANDLE}, null, 2),
		]);
	});

	it('should not open a dialog when a drag selection ends on the mark', async () => {
		const screen = await renderToolResultModal();
		const input = screen.getByRole('region', {name: 'Input'});

		await userEvent.dragAndDrop(input.getByText('"file"'), input.getByText('forecast.pdf'));

		await expect.element(input.getByText('forecast.pdf')).toBeVisible();
		await expect.element(screen.getByRole('dialog', {name: INPUT_DIALOG})).not.toBeInTheDocument();
	});

	it('should not open a dialog on a right-click on the mark', async () => {
		const screen = await renderToolResultModal();
		const mark = screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf');

		await userEvent.click(mark, {button: 'right'});

		await expect.element(mark).toBeVisible();
		await expect.element(screen.getByRole('dialog', {name: INPUT_DIALOG})).not.toBeInTheDocument();
	});

	it('should not open a dialog on a click on the text of the line of a mark', async () => {
		const screen = await renderToolResultModal();

		await userEvent.click(screen.getByRole('region', {name: 'Input'}).getByText('"file"'));

		await expect.element(screen.getByRole('dialog', {name: INPUT_DIALOG})).not.toBeInTheDocument();
	});

	it.for([
		['nested handles', {...HANDLE, meta: {type: 'drive', id: 'file-2'}}, '"file-2"', 'inner.pdf'],
		[
			'sibling handles, cursor at the second',
			{first: HANDLE, second: {type: 'drive', id: 'file-2'}},
			'"file-2"',
			'inner.pdf',
		],
		[
			'sibling handles, cursor at the first',
			{first: HANDLE, second: {type: 'drive', id: 'file-2'}},
			'"file-1"',
			'outer.pdf',
		],
	] as const)(
		'should open the mark that precedes the cursor when a line has two marks: %s',
		async ([, value, token, fileName]) => {
			const handles = collectDocumentHandles([
				createDocumentContent({handle: HANDLE, metadata: {fileName: 'outer.pdf'}}),
				createDocumentContent({handle: {type: 'drive', id: 'file-2'}, metadata: {fileName: 'inner.pdf'}}),
			]);
			const screen = await render(
				<DocumentMarkEditor
					handles={handles}
					dialogTitle="Document in the editor"
					value={JSON.stringify(value)}
					readOnly
					language="json"
				/>,
			);

			await userEvent.click(screen.getByText(token));
			await userEvent.keyboard('{Enter}');

			const dialog = screen.getByRole('dialog', {name: 'Document in the editor'});
			await expect.element(dialog.getByRole('listitem', {name: fileName})).toBeVisible();
		},
	);

	it('should not open a dialog on Enter on a line without a mark', async () => {
		const screen = await renderToolResultModal();

		await userEvent.click(screen.getByRole('region', {name: 'Input'}).getByText('"type"'));
		await userEvent.keyboard('{Enter}');

		await expect.element(screen.getByRole('dialog', {name: INPUT_DIALOG})).not.toBeInTheDocument();
	});

	it('should show a file name with Markdown syntax as plain text on hover', async () => {
		const fileName = '**bold** [link](https://x.test) <b>b</b> `code`.pdf';
		const screen = await renderToolResultModal({document: {fileName}});

		await userEvent.hover(screen.getByRole('region', {name: 'Input'}).getByText(/\*\*bold\*\*/));

		await expect.poll(getHoverText).toContain(fileName);
		expect(
			document.querySelector('.monaco-hover strong, .monaco-hover a, .monaco-hover b, .monaco-hover code'),
		).toBeNull();
	});

	it('should show the hover of a mark on the first line of a dialog editor without clipping it', async () => {
		const screen = await render(<ConversationMessage actor="USER" content={createContent({object: HANDLE})} />);

		await userEvent.click(screen.getByRole('button', {name: 'Expand forecast.pdf', exact: true}));
		await userEvent.hover(screen.getByRole('dialog', {name: 'User message'}).getByText('forecast.pdf'));
		await expect.poll(getHoverText).toContain('Click to preview or download');

		// Clipping by an overflow ancestor has no role or state to read, so the test reads the geometry:
		// the popup is inside the viewport and each corner of it is the topmost element at its point.
		const hover = [...document.querySelectorAll<HTMLElement>('.monaco-resizable-hover')].find(
			(node) => node.textContent,
		);
		const {top, left, right, bottom} = hover!.getBoundingClientRect();
		expect(top).toBeGreaterThanOrEqual(0);
		expect(left).toBeGreaterThanOrEqual(0);
		expect(right).toBeLessThanOrEqual(window.innerWidth);
		expect(bottom).toBeLessThanOrEqual(window.innerHeight);
		for (const [x, y] of [
			[left + 1, top + 1],
			[right - 1, top + 1],
			[left + 1, bottom - 1],
			[right - 1, bottom - 1],
		]) {
			expect(hover!.contains(document.elementFromPoint(x!, y!))).toBe(true);
		}

		await userEvent.click(screen.getByRole('dialog', {name: 'User message'}).getByRole('button', {name: 'Close'}));

		await expect.poll(() => document.querySelectorAll('.monaco-resizable-hover').length).toBe(0);
	});

	it('should shorten a long file name in the mark and keep the full name on hover', async () => {
		const fileName = `${'a'.repeat(20)}-middle-${'z'.repeat(20)}.pdf`;
		const screen = await renderToolResultModal({document: {fileName}});

		const mark = screen.getByRole('region', {name: 'Input'}).getByText(`${'a'.repeat(11)}…${'z'.repeat(7)}.pdf`);
		await expect.element(mark).toBeVisible();
		await userEvent.hover(mark);

		await expect.poll(getHoverText).toContain(fileName);
	});

	it('should give the dialog of a mark a short visible title', async () => {
		const screen = await renderToolResultModal();

		await userEvent.click(screen.getByRole('region', {name: 'Input'}).getByText('forecast.pdf'));

		const title = screen.getByRole('heading', {name: INPUT_DIALOG});
		// Visually hidden text has no role or state to read, so the test reads the utility class.
		await expect.element(title).not.toHaveClass('sr-only');
		await expect.element(screen.getByText('1 document in forecast.pdf')).not.toBeInTheDocument();
	});

	it('should mark the handle in the message details', async () => {
		const screen = await render(<ConversationMessage actor="USER" content={createContent({object: {file: HANDLE}})} />);

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));
		const details = screen.getByRole('dialog', {name: 'User message'});
		await userEvent.click(details.getByText('forecast.pdf', {exact: true}));

		const dialog = screen.getByRole('dialog', {name: 'Document', exact: true});
		await expect.element(dialog.getByRole('listitem', {name: 'forecast.pdf'})).toBeVisible();
		await expect.element(dialog.getByRole('heading', {name: 'Document', exact: true})).toBeVisible();
	});

	it('should not mark a handle in the text of a message', async () => {
		const text = `Attached: ${JSON.stringify(HANDLE)}`;
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[
					{contentType: 'TEXT', text},
					createDocumentContent({handle: HANDLE, metadata: {fileName: 'forecast.pdf'}}),
				]}
			/>,
		);

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));
		await userEvent.click(screen.getByRole('tab', {name: 'Source'}));

		await expect.element(screen.getByRole('dialog', {name: 'User message'}).getByRole('textbox')).toBeVisible();
		await expect.element(screen.getByRole('dialog').getByText('forecast.pdf')).not.toBeInTheDocument();
	});

	it('should update the marks when the content changes', async () => {
		const screen = await renderToolResultModal();
		const input = screen.getByRole('region', {name: 'Input'});
		await expect.element(input.getByText('forecast.pdf')).toBeVisible();

		await screen.rerender(
			<ToolResultModal
				toolName="getWeather"
				description={null}
				input={{file: HANDLE}}
				argumentDocuments={createArgumentDocuments({fileName: 'renamed.pdf'})}
				content={createContent({fileName: 'renamed.pdf'})}
				onClose={vi.fn()}
			/>,
		);

		await expect.element(input.getByText('renamed.pdf')).toBeVisible();
		await expect.element(input.getByText('forecast.pdf')).not.toBeInTheDocument();
	});
});
