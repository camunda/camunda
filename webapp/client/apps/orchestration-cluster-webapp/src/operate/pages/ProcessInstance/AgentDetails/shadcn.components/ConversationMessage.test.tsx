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
import {HttpResponse} from 'msw';
import {it} from '#/vitest-modules/test-extend';
import {mockGetDocumentEndpoint} from '#/shared-test-modules/mock-handlers';
import {createDocumentContent} from '#/shared-test-modules/api-mocks/documents';
import {ConversationMessage} from './ConversationMessage';

vi.mock('#/operate/shared/Editors/LazyMonacoEditor', () => import('#/shared-test-modules/lazy-monaco-editor'));

describe('<ConversationMessage />', () => {
	it.for([
		['SYSTEM', 'System', 'System prompt'],
		['USER', 'User', 'User message'],
		['ASSISTANT', 'Assistant', 'Assistant message'],
	] as const)('should label %s messages and open their markdown details', async ([actor, label, title]) => {
		const screen = await render(
			<ConversationMessage actor={actor} content={[{contentType: 'TEXT', text: 'Hello **world**'}]} />,
		);

		const message = screen.getByRole('article', {name: title});
		await expect.element(message.getByText(label)).toBeVisible();

		await userEvent.click(message.getByRole('button', {name: 'Expand'}));

		const dialog = screen.getByRole('dialog', {name: title});
		await expect.element(dialog.getByRole('tab', {name: 'Preview'})).toHaveAttribute('aria-selected', 'true');
		await expect.element(dialog.getByRole('strong')).toHaveTextContent('world');
		await expect.element(dialog.getByRole('button', {name: 'Copy'})).toBeVisible();

		await userEvent.click(dialog.getByRole('tab', {name: 'Source'}));
		await expect.element(dialog.getByRole('textbox', {name: 'Value'})).toBeInTheDocument();

		await userEvent.click(dialog.getByRole('button', {name: 'Close'}));
		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
		await expect.element(message.getByRole('button', {name: 'Expand'})).toHaveFocus();
	});

	it('should reopen the details in preview mode', async () => {
		const screen = await render(
			<ConversationMessage actor="USER" content={[{contentType: 'TEXT', text: 'Plain text'}]} />,
		);

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));
		await userEvent.click(screen.getByRole('tab', {name: 'Source'}));
		await userEvent.keyboard('{Escape}');
		await userEvent.keyboard('{Escape}');
		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));

		await expect.element(screen.getByRole('tab', {name: 'Preview'})).toHaveAttribute('aria-selected', 'true');
	});

	it('should show object content as formatted JSON with source-only details', async () => {
		const screen = await render(
			<ConversationMessage actor="ASSISTANT" content={[{contentType: 'OBJECT', object: {kind: 'metadata'}}]} />,
		);

		await expect.element(screen.getByText('"kind": "metadata"', {exact: false})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Expand'}));

		const dialog = screen.getByRole('dialog', {name: 'Assistant message'});
		await expect.element(dialog.getByRole('textbox', {name: 'Value'})).toBeInTheDocument();
		await expect.element(dialog.getByRole('tab', {name: 'Preview'})).not.toBeInTheDocument();
		await expect.element(dialog.getByRole('button', {name: 'Copy'})).toBeVisible();
	});

	it('should render assistant reasoning without its payload or actions', async () => {
		const reasoning = ['Review the complete evidence before deciding.', 'A'.repeat(500)].join('\n');
		const screen = await render(
			<ConversationMessage
				actor="ASSISTANT"
				content={[
					{
						contentType: 'OBJECT',
						object: {
							'camunda.agenticai.content.type': 'reasoning',
							payload: {signature: 'provider-secret'},
							text: reasoning,
						},
					},
					{
						contentType: 'OBJECT',
						object: {'camunda.agenticai.content.type': 'reasoning', text: ' \n\t '},
					},
					{contentType: 'TEXT', text: 'Final assistant answer'},
				]}
			/>,
		);

		const note = screen.getByRole('region', {name: 'Thinking'});
		await expect.element(note).toHaveTextContent(`Thinking${reasoning.replace('\n', ' ')}`);
		await expect.element(note.getByRole('button')).not.toBeInTheDocument();
		await expect.element(screen.getByText('provider-secret', {exact: false})).not.toBeInTheDocument();
		await expect.element(screen.getByText('Final assistant answer')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Expand'})).toBeInTheDocument();
	});

	it('should render reasoning objects of other actors as plain JSON', async () => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[
					{
						contentType: 'OBJECT',
						object: {'camunda.agenticai.content.type': 'reasoning', text: 'Assistant-only reasoning'},
					},
				]}
			/>,
		);

		await expect.element(screen.getByText('"text": "Assistant-only reasoning"', {exact: false})).toBeVisible();
		await expect.element(screen.getByRole('region', {name: 'Thinking'})).not.toBeInTheDocument();
	});

	it('should render metrics, content, documents and tool calls in order', async () => {
		const screen = await render(
			<ConversationMessage
				actor="ASSISTANT"
				content={[
					{contentType: 'TEXT', text: 'Answer introduction'},
					createDocumentContent({metadata: {fileName: 'evidence.txt'}}),
				]}
				metrics={{
					inputTokens: 2,
					outputTokens: 1,
					cacheCreationTokenCount: null,
					cacheReadTokenCount: null,
					reasoningTokenCount: 1,
					durationMs: 1500,
				}}
				toolCalls={[{toolCallId: 'tool-call', toolName: 'inspect_evidence', elementId: null, arguments: null}]}
			/>,
		);

		await expect
			.element(screen.getByRole('article', {name: 'Assistant message'}))
			.toMatchTextContent(/^Assistant3\stokens1\.50sAnswer introduction.*evidence\.txt.*Tool callsinspect_evidence$/);
	});

	it('should show a document block as a chip at its position', async () => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[
					{contentType: 'TEXT', text: 'Before'},
					createDocumentContent({metadata: {fileName: 'evidence.txt', size: 1536}}),
					{contentType: 'TEXT', text: 'After'},
				]}
			/>,
		);

		await expect
			.element(screen.getByRole('article', {name: 'User message'}))
			.toMatchTextContent(/Before.*evidence\.txt1\.5 KiB.*After/);
		await expect.element(screen.getByRole('list', {name: 'Documents'})).not.toBeInTheDocument();
		const chip = screen.getByRole('group', {name: 'evidence.txt'});
		await expect.element(chip.getByRole('button', {name: 'Preview document for evidence.txt'})).toBeVisible();
		await expect.element(chip.getByRole('link', {name: 'Download document for evidence.txt'})).toBeVisible();
	});

	it('should tag a document block without the delivery fields as content sent', async () => {
		const screen = await render(
			<ConversationMessage actor="USER" content={[createDocumentContent({metadata: {fileName: 'plain.pdf'}})]} />,
		);

		const dot = screen.getByRole('group', {name: 'plain.pdf'}).getByRole('img', {name: 'Content sent'});
		await expect.element(dot).toBeVisible();

		await userEvent.hover(dot);

		await expect
			.element(screen.getByRole('tooltip'))
			.toHaveTextContent('Content sentThe model got the content of the file.');
	});

	it('should show the delivery tooltip when the dot gets the keyboard focus', async () => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[createDocumentContent({delivery: 'REFERENCE', metadata: {fileName: 'reference.pdf'}})]}
			/>,
		);

		const dot = screen.getByRole('img', {name: 'Metadata only'});
		dot.element().focus();

		await expect.element(dot).toHaveFocus();
		await expect
			.element(screen.getByRole('tooltip'))
			.toHaveTextContent('Metadata onlyThe model got the name, type and size of the file, not its content.');
	});

	it.for([
		['an explicit content delivery', {delivery: 'CONTENT', handle: {type: 'drive', id: 'file-1'}}],
		['an empty handle', {handle: {}}],
		['an explicit null delivery', {delivery: null}],
	] as const)('should tag a document block with %s as content sent', async ([, fields]) => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[createDocumentContent({...fields, metadata: {fileName: 'plain.pdf'}})]}
			/>,
		);

		await expect
			.element(screen.getByRole('group', {name: 'plain.pdf'}).getByRole('img', {name: 'Content sent'}))
			.toBeVisible();
	});

	it('should tag a document block with the reference delivery as metadata only', async () => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[
					createDocumentContent({
						delivery: 'REFERENCE',
						handle: {type: 'drive', id: 'file-1'},
						metadata: {fileName: 'reference.pdf'},
					}),
				]}
			/>,
		);

		const dot = screen.getByRole('group', {name: 'reference.pdf'}).getByRole('img', {name: 'Metadata only'});
		await expect.element(dot).toBeVisible();
		await expect.element(screen.getByRole('img', {name: 'Content sent'})).not.toBeInTheDocument();

		await userEvent.hover(dot);

		await expect
			.element(screen.getByRole('tooltip'))
			.toHaveTextContent('Metadata onlyThe model got the name, type and size of the file, not its content.');
	});

	it.for([
		['an unknown delivery', {delivery: 'FUTURE_DELIVERY'}],
		['a handle without an id', {handle: {type: 'drive'}}],
		['a handle with a blank type', {handle: {type: ' ', id: 'file-1'}}],
		['a handle that is not an object', {handle: 'file-1'}],
	] as const)('should show a chip without a tag for %s and render the conversation', async ([, fields]) => {
		const screen = await render(
			<ConversationMessage
				actor="ASSISTANT"
				content={[
					{contentType: 'TEXT', text: 'Answer'},
					createDocumentContent({...fields, metadata: {fileName: 'odd.pdf'}}),
				]}
			/>,
		);

		const chip = screen.getByRole('group', {name: 'odd.pdf'});
		await expect.element(chip).toBeVisible();
		await expect.element(chip).toHaveTextContent('odd.pdf1 KiB');
		await expect.element(chip.getByRole('img')).not.toBeInTheDocument();
		await expect.element(screen.getByText('Answer')).toBeVisible();
	});

	it('should show no size for a document without a known size', async () => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[createDocumentContent({metadata: {fileName: 'sizeless.pdf', size: undefined}})]}
			/>,
		);

		const chip = screen.getByRole('group', {name: 'sizeless.pdf'});
		await expect.element(chip).toHaveTextContent('sizeless.pdf');
		await expect.element(chip).not.toHaveTextContent('NaN');
	});

	it('should show the expired tag and disable the actions of an expired document', async () => {
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[createDocumentContent({metadata: {fileName: 'old.pdf', expiresAt: '2000-01-01T00:00:00.000Z'}})]}
			/>,
		);

		const chip = screen.getByRole('group', {name: 'old.pdf'});
		await expect.element(chip.getByText('Expired')).toBeVisible();
		await expect.element(chip.getByRole('button', {name: 'Preview document for old.pdf'})).toBeDisabled();
		await expect.element(chip.getByRole('button', {name: 'Download document for old.pdf'})).toBeDisabled();
	});

	it('should open the document preview from a chip', async ({worker}) => {
		worker.use(mockGetDocumentEndpoint({successResponse: HttpResponse.arrayBuffer(new ArrayBuffer(8))}));
		const screen = await render(
			<ConversationMessage
				actor="USER"
				content={[
					createDocumentContent({
						metadata: {fileName: 'photo.png', contentType: 'image/png'},
					}),
				]}
			/>,
		);

		await userEvent.click(screen.getByRole('button', {name: 'Preview document for photo.png'}));

		await expect.element(screen.getByRole('dialog', {name: 'Preview: photo.png'})).toBeVisible();
	});

	describe('handle JSON of a document', () => {
		const HANDLE = {type: 'camunda.agenticai.documentHandle', id: 'doc_0123456789ab'};
		const FULL_HANDLE = {...HANDLE, fileName: 'a.pdf', contentType: 'application/pdf', size: 123};
		const DOCUMENT = createDocumentContent({handle: HANDLE, metadata: {fileName: 'a.pdf'}});

		it('should hide the JSON block of the handle and put Expand and Copy next to its chip', async () => {
			const screen = await render(
				<ConversationMessage
					actor="USER"
					content={[{contentType: 'OBJECT', object: FULL_HANDLE}, DOCUMENT, {contentType: 'TEXT', text: 'After'}]}
				/>,
			);

			const message = screen.getByRole('article', {name: 'User message'});
			await expect.element(message.getByText('doc_0123456789ab', {exact: false})).not.toBeInTheDocument();
			await expect.element(message.getByText('After')).toBeVisible();
			const chip = message.getByRole('group', {name: 'a.pdf'});
			await expect.element(chip).toBeVisible();
			await expect.element(chip.getByRole('button', {name: 'Expand a.pdf', exact: true})).not.toBeInTheDocument();
			await expect.element(message.getByRole('button', {name: 'Expand a.pdf', exact: true})).toBeInTheDocument();
			await expect
				.element(message.getByRole('button', {name: 'Copy a.pdf to clipboard', exact: true}))
				.toBeInTheDocument();
		});

		it('should open the JSON of the handle from the chip, with its marks', async () => {
			const screen = await render(
				<ConversationMessage actor="USER" content={[{contentType: 'OBJECT', object: FULL_HANDLE}, DOCUMENT]} />,
			);

			await userEvent.click(screen.getByRole('button', {name: 'Expand a.pdf', exact: true}));

			const dialog = screen.getByRole('dialog', {name: 'User message'});
			await expect
				.element(dialog.getByRole('textbox', {name: 'Value'}))
				.toHaveValue(JSON.stringify(FULL_HANDLE, null, 2));
			await expect.element(dialog.getByRole('tab', {name: 'Preview'})).not.toBeInTheDocument();

			await userEvent.click(dialog.getByRole('button', {name: 'Close'}));
			await expect.element(screen.getByRole('button', {name: 'Expand a.pdf', exact: true})).toHaveFocus();
		});

		it('should copy the JSON of the handle from the chip', async () => {
			const writeText = vi.fn().mockResolvedValue(undefined);
			Object.defineProperty(navigator, 'clipboard', {value: {writeText}, configurable: true, writable: true});
			const screen = await render(
				<ConversationMessage actor="USER" content={[{contentType: 'OBJECT', object: FULL_HANDLE}, DOCUMENT]} />,
			);

			await userEvent.click(screen.getByRole('button', {name: 'Copy a.pdf to clipboard', exact: true}));

			expect(writeText).toHaveBeenCalledWith(JSON.stringify(FULL_HANDLE, null, 2));
		});

		it('should hide a text block with the JSON of a list of handles and open its text', async () => {
			const other = {type: 'camunda.agenticai.documentHandle', id: 'doc_ba9876543210'};
			const text = JSON.stringify([FULL_HANDLE, other]);
			const screen = await render(
				<ConversationMessage
					actor="USER"
					content={[
						{contentType: 'TEXT', text},
						DOCUMENT,
						createDocumentContent({handle: other, metadata: {fileName: 'b.pdf'}}),
					]}
				/>,
			);

			await expect.element(screen.getByText('doc_0123456789ab', {exact: false})).not.toBeInTheDocument();
			await userEvent.click(screen.getByRole('button', {name: 'Expand b.pdf', exact: true}));

			await expect
				.element(screen.getByRole('dialog', {name: 'User message'}).getByRole('textbox', {name: 'Value'}))
				.toHaveValue(text);
		});

		it('should keep a block with more than the handle, with its own actions, and give the chip none', async () => {
			const screen = await render(
				<ConversationMessage
					actor="USER"
					content={[{contentType: 'OBJECT', object: {status: 'ok', attachment: FULL_HANDLE}}, DOCUMENT]}
				/>,
			);

			await expect.element(screen.getByText('"status": "ok"', {exact: false})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Expand', exact: true})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Expand a.pdf', exact: true})).not.toBeInTheDocument();
			await expect
				.element(screen.getByRole('button', {name: 'Copy a.pdf to clipboard', exact: true}))
				.not.toBeInTheDocument();
		});

		it('should give a chip without a block of its handle no Expand and Copy', async () => {
			const screen = await render(<ConversationMessage actor="USER" content={[DOCUMENT]} />);

			await expect.element(screen.getByRole('group', {name: 'a.pdf'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Expand a.pdf', exact: true})).not.toBeInTheDocument();
		});
	});
});
