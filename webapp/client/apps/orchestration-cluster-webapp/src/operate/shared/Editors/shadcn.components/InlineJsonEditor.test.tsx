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
import {useState} from 'react';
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
		const monaco = await import('monaco-editor');
		const models = monaco.editor.getModels().filter((model) => model.getLanguageId() === 'json');
		if (models.length > 0) {
			const getWorker = await monaco.json.getWorker();
			await Promise.all(
				models.map(async (model) => {
					const worker = await getWorker(model.uri);
					await worker.parseJSONDocument(model.uri.toString());
				}),
			);
		}
		await cleanup();
		vi.restoreAllMocks();
		notificationsStore.reset();
		toast.dismiss();
	});

	it('should fetch the full value once while pending and support keyboard copying', async () => {
		const resolvers: ((value: string) => void)[] = [];
		const onCopy = vi.fn(() => new Promise<string>((resolve) => resolvers.push(resolve)));
		const screen = await render(<InlineJsonEditor value='"truncated' isTruncatedValue onCopy={onCopy} />);
		const copy = screen.getByRole('button', {name: /^Copy value: /});

		await userEvent.tab();
		await userEvent.keyboard('{Enter}');
		await expect.element(copy).toHaveAttribute('aria-disabled', 'true');
		await userEvent.click(copy, {force: true});
		await userEvent.keyboard(' ');

		expect(onCopy).toHaveBeenCalledOnce();
		expect(navigator.clipboard.writeText).not.toHaveBeenCalled();

		resolvers[0]?.('"full value"');

		await expect.element(copy).toHaveAttribute('aria-disabled', 'false');
		expect(navigator.clipboard.writeText).toHaveBeenCalledExactlyOnceWith('"full value"');
	});

	it('should report a clipboard failure and retry on the next click', async () => {
		vi.mocked(navigator.clipboard.writeText).mockRejectedValueOnce(new Error('Denied'));
		const screen = await render(
			<>
				<InlineJsonEditor value="42" />
				<Toaster />
				<Notifications />
			</>,
		);
		const copy = screen.getByRole('button', {name: /^Copy value: /});

		await userEvent.click(copy);

		await expect.element(screen.getByText('Failed to copy value to clipboard')).toBeVisible();

		await userEvent.click(copy);

		await expect.element(screen.getByText('Copied value to clipboard')).toBeVisible();
		expect(navigator.clipboard.writeText).toHaveBeenCalledTimes(2);
	});

	it.for(['true', 'false', 'null', '12345'])(
		'should keep %s typed text on Escape and report it valid',
		async (typed) => {
			const onValidate = vi.fn();
			const Form = () => {
				const [value, setValue] = useState('');
				return <InlineJsonEditor value={value} onChange={setValue} onValidate={onValidate} isModified autoFocus />;
			};
			const screen = await render(<Form />);
			const editor = screen.getByRole('textbox', {name: 'Value', exact: true});

			await expect.element(editor).toHaveFocus();
			await userEvent.keyboard(typed);
			await userEvent.keyboard('{Escape}');

			await expect.element(editor).not.toHaveFocus();
			await expect.element(screen.getByText(typed, {exact: true})).toBeVisible();
			expect(onValidate).toHaveBeenLastCalledWith(true);
		},
	);

	it('should expose the id and toggle aria-invalid with the field error', async () => {
		const onChange = vi.fn();
		const screen = await render(
			<InlineJsonEditor id="variable-value" value="false" onChange={onChange} fieldError="Invalid value" />,
		);
		const editor = screen.getByRole('textbox', {name: 'Value', exact: true});

		await expect.element(editor).toHaveAttribute('id', 'variable-value-editor');
		await expect.element(editor).toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByText('Invalid value', {exact: true})).toBeVisible();

		await screen.rerender(<InlineJsonEditor id="variable-value" value="false" onChange={onChange} />);

		await expect.element(editor).toHaveAttribute('aria-invalid', 'false');
		await expect.element(screen.getByText('Invalid value', {exact: true})).not.toBeInTheDocument();
	});

	it('should let Tab leave the editor', async () => {
		const screen = await render(
			<>
				<InlineJsonEditor value="true" onChange={vi.fn()} />
				<button>Next</button>
			</>,
		);

		await userEvent.click(screen.getByText('true', {exact: true}));
		await userEvent.tab();

		await expect.element(screen.getByRole('button', {name: 'Next'})).toHaveFocus();
	});

	it('should show the field error for read-only content', async () => {
		const screen = await render(<InlineJsonEditor value="42" fieldError="Invalid value" />);

		await expect.element(screen.getByText('Invalid value', {exact: true})).toBeVisible();
	});
});
