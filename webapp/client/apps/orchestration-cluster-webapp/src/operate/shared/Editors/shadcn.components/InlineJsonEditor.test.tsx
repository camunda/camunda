/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeAll, beforeEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup, render} from 'vitest-browser-react';
import {Toaster, toast} from '@camunda/design-system';
import {it} from '#/vitest-modules/test-extend';
import {preloadMonaco} from '#/vitest-modules/preload-monaco';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {InlineJsonEditor} from './InlineJsonEditor';

describe('InlineJsonEditor', () => {
	beforeAll(preloadMonaco, 120_000);

	beforeEach(() => {
		vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
	});

	afterEach(async () => {
		await cleanup();
		vi.restoreAllMocks();
		notificationsStore.reset();
		toast.dismiss();
	});

	it('should fetch the full value once while pending and support keyboard copying', async () => {
		const resolvers: ((value: string) => void)[] = [];
		const onCopy = () => new Promise<string>((resolve) => resolvers.push(resolve));
		const screen = await render(<InlineJsonEditor value='"truncated' isTruncatedValue onCopy={onCopy} />);
		const copy = screen.getByRole('button', {name: /^Copy value: /});

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await expect.element(copy).toHaveAttribute('aria-disabled', 'true');
		await expect.element(screen.getByRole('status').filter({hasText: 'Copying value'})).toBeInTheDocument();
		await userEvent.click(copy, {force: true});
		await userEvent.keyboard(' ');

		expect(navigator.clipboard.writeText).not.toHaveBeenCalled();

		resolvers[0]!('"full value"');

		await expect.element(copy).toHaveAttribute('aria-disabled', 'false');
		expect(navigator.clipboard.writeText).toHaveBeenCalledExactlyOnceWith('"full value"');
	});

	it('should retry copying after a clipboard error and keep formatted JSON content', async () => {
		vi.mocked(navigator.clipboard.writeText).mockRejectedValueOnce(new Error('Denied'));
		const screen = await render(
			<>
				<InlineJsonEditor value='{"a":1}' />
				<Toaster />
				<Notifications />
			</>,
		);
		const copy = screen.getByRole('button', {name: /^Copy value: /});

		await userEvent.click(copy);

		await expect.element(screen.getByText('Failed to copy value to clipboard')).toBeVisible();

		await userEvent.click(copy);

		await expect.element(screen.getByText('Copied value to clipboard')).toBeVisible();
		expect(navigator.clipboard.writeText).toHaveBeenLastCalledWith('{\n\t"a": 1\n}');
	});

	it('should show a full-value fetch error and skip clipboard write when copy fetch fails', async () => {
		const screen = await render(
			<>
				<InlineJsonEditor value='"truncated' isTruncatedValue onCopy={async () => Promise.reject(new Error('Nope'))} />
				<Toaster />
				<Notifications />
			</>,
		);
		const copy = screen.getByRole('button', {name: /^Copy value: /});

		await userEvent.click(copy);

		await expect.element(screen.getByText('Failed to fetch full value')).toBeVisible();
		expect(navigator.clipboard.writeText).not.toHaveBeenCalled();
	});

	describe('editable mode', () => {
		afterEach(async () => {
			const monaco = await import('monaco-editor');
			const models = monaco.editor.getModels().filter((model) => model.getLanguageId() === 'json');
			const getWorker = await monaco.json.getWorker();
			await Promise.all(
				models.map(async (model) => {
					const worker = await getWorker(model.uri);
					await worker.parseJSONDocument(model.uri.toString());
				}),
			);
		});

		it.for(['true', 'false', 'null', '12345'])('should keep %s typed text on Escape', async (typed) => {
			const screen = await render(<InlineJsonEditor value="" onChange={() => {}} isModified autoFocus />);
			const editor = screen.getByRole('textbox', {name: 'Value', exact: true});

			await expect.element(editor).toHaveFocus();
			await userEvent.keyboard(typed);
			await userEvent.keyboard('{Escape}');

			await expect.element(editor).not.toHaveFocus();
			await expect.element(screen.getByText(typed, {exact: true})).toBeVisible();
		});

		it('should keep invalid typed text on Escape', async () => {
			const screen = await render(<InlineJsonEditor value="" onChange={() => {}} isModified autoFocus />);
			const editor = screen.getByRole('textbox', {name: 'Value', exact: true});

			await expect.element(editor).toHaveFocus();
			await userEvent.keyboard('truex');
			await userEvent.keyboard('{Escape}');

			await expect.element(editor).not.toHaveFocus();
			await expect.element(screen.getByText('truex', {exact: true})).toBeVisible();
		});

		it('should toggle aria-invalid with the field error', async () => {
			const screen = await render(
				<InlineJsonEditor id="variable-value" value="false" onChange={() => {}} fieldError="Invalid value" />,
			);
			const editor = screen.getByRole('textbox', {name: 'Value', exact: true});

			await expect.element(editor).toHaveAttribute('aria-invalid', 'true');
			await expect.element(screen.getByText('Invalid value', {exact: true})).toBeVisible();

			await screen.rerender(<InlineJsonEditor id="variable-value" value="false" onChange={() => {}} />);

			await expect.element(editor).toHaveAttribute('aria-invalid', 'false');
			await expect.element(screen.getByText('Invalid value', {exact: true})).not.toBeInTheDocument();
		});

		it('should let Tab leave the editor', async () => {
			const screen = await render(
				<>
					<InlineJsonEditor value="true" onChange={() => {}} />
					<button>Next</button>
				</>,
			);

			await userEvent.click(screen.getByText('true', {exact: true}));
			await userEvent.tab();

			await expect.element(screen.getByRole('button', {name: 'Next'})).toHaveFocus();
		});
	});

	it('should show a copy hint when hovering the value', async () => {
		const screen = await render(<InlineJsonEditor value='"value"' />);

		await userEvent.hover(screen.getByRole('button', {name: /^Copy value: /}));

		await expect.element(screen.getByRole('tooltip', {name: 'Copy to clipboard'})).toBeVisible();
	});

	it('should show a copy hint when the value is focused with the keyboard', async () => {
		const screen = await render(<InlineJsonEditor value='"value"' />);

		await userEvent.tab();

		await expect.element(screen.getByRole('button', {name: /^Copy value: /})).toHaveFocus();
		await expect.element(screen.getByRole('tooltip', {name: 'Copy to clipboard'})).toBeVisible();
	});

	it('should not repeat the copy hint in the accessible description of the value', async () => {
		const screen = await render(<InlineJsonEditor value='"value"' />);
		const value = screen.getByRole('button', {name: /^Copy value: /});

		await userEvent.hover(value);
		await expect.element(screen.getByRole('tooltip', {name: 'Copy to clipboard'})).toBeVisible();

		await expect.element(value).not.toHaveAccessibleDescription();
	});
});
