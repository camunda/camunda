/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useRef} from 'react';
import {afterEach, describe, expect, vi, beforeAll} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup, render} from 'vitest-browser-react';
import {it} from '#/vitest-modules/test-extend';
import type {EditorHandle} from '#/operate/shared/Editors/MonacoEditor';
import {RichTextEditor} from './RichTextEditor';
import {preloadMonaco} from '#/vitest-modules/preload-monaco';

describe('RichTextEditor', () => {
	beforeAll(preloadMonaco, 120_000);

	afterEach(async () => {
		await cleanup();
	});

	it('should expose the editor id and invalid state on the Monaco input', async () => {
		const screen = await render(
			<RichTextEditor id="variable-value" value="true" isInvalid onChange={vi.fn()} autoFocus={false} />,
		);
		const editor = screen.getByRole('textbox', {name: 'Value', exact: true});

		await expect.element(editor).toHaveAttribute('id', 'variable-value-editor');
		await expect.element(editor).toHaveAttribute('aria-invalid', 'true');
	});

	it('should report edits through onChange', async () => {
		const onChange = vi.fn();
		const screen = await render(
			<RichTextEditor id="variable-value" value="true" onChange={onChange} autoFocus={false} />,
		);

		await userEvent.click(screen.getByText('true', {exact: true}));
		await userEvent.keyboard('{End}x');

		await expect.poll(() => onChange).toHaveBeenCalledWith('truex');
	});

	it('should show and hide validation markers through its handle', async () => {
		const onValidate = vi.fn();
		function Host() {
			const handle = useRef<EditorHandle | null>(null);

			return (
				<>
					<button type="button" onClick={() => handle.current?.showMarkers()}>
						Show markers
					</button>
					<button type="button" onClick={() => handle.current?.hideMarkers()}>
						Hide markers
					</button>
					<RichTextEditor
						value="!"
						autoFocus={false}
						onValidate={onValidate}
						onMount={(editor) => {
							handle.current = editor;
						}}
					/>
				</>
			);
		}
		const screen = await render(<Host />);
		await expect.element(screen.getByRole('textbox', {name: 'Value', exact: true})).toBeVisible();

		await expect.poll(() => onValidate).toHaveBeenLastCalledWith(false);

		await userEvent.click(screen.getByRole('button', {name: 'Show markers'}));

		await expect.element(screen.getByRole('button', {name: /Close/})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Hide markers'}));

		await expect.element(screen.getByRole('button', {name: /Close/})).not.toBeInTheDocument();
	});

	it('should validate against its schema and clear diagnostics when the schema is removed', async () => {
		const onValidate = vi.fn();
		const schema = {type: 'object', properties: {count: {type: 'number'}}};
		const screen = await render(
			<RichTextEditor value='{"count":"invalid"}' jsonSchema={schema} onValidate={onValidate} autoFocus={false} />,
		);

		await expect.poll(() => onValidate).toHaveBeenLastCalledWith(false);

		await screen.rerender(<RichTextEditor value='{"count":"invalid"}' onValidate={onValidate} autoFocus={false} />);

		await expect.poll(() => onValidate).toHaveBeenLastCalledWith(true);
	});

	it('should keep schemas isolated between editor models', async () => {
		const onValidateNumber = vi.fn();
		const onValidateString = vi.fn();
		const numberSchema = {type: 'number'};
		const stringSchema = {type: 'string'};
		const screen = await render(
			<>
				<RichTextEditor value='"text"' jsonSchema={numberSchema} onValidate={onValidateNumber} autoFocus={false} />
				<RichTextEditor value="42" jsonSchema={stringSchema} onValidate={onValidateString} autoFocus={false} />
			</>,
		);
		await expect.poll(() => onValidateNumber).toHaveBeenLastCalledWith(false);
		await expect.poll(() => onValidateString).toHaveBeenLastCalledWith(false);

		await screen.rerender(
			<>
				<RichTextEditor value='"text"' jsonSchema={numberSchema} onValidate={onValidateNumber} autoFocus={false} />
				<RichTextEditor value='"text"' jsonSchema={stringSchema} onValidate={onValidateString} autoFocus={false} />
			</>,
		);

		await expect.poll(() => onValidateString).toHaveBeenLastCalledWith(true);
		expect(onValidateNumber).toHaveBeenLastCalledWith(false);
	});
});
