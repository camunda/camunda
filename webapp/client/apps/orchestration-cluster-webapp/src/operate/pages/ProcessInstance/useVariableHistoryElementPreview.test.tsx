/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup, render} from 'vitest-browser-react';
import {it} from '#/vitest-modules/test-extend';
import {VariableHistoryProvider} from './VariableHistoryProvider';
import {useVariableHistoryContext} from './useVariableHistoryContext';
import {useVariableHistoryElementPreview} from './useVariableHistoryElementPreview';

afterEach(async () => {
	await cleanup();
});

const PreviewButton: React.FC<{elementId: string; label: string}> = ({elementId, label}) => {
	const handlers = useVariableHistoryElementPreview(elementId);

	return (
		<button type="button" {...handlers}>
			{label}
		</button>
	);
};

const PreviewLabel: React.FC = () => {
	const {previewElementId} = useVariableHistoryContext();
	return <span>{previewElementId ?? 'none'}</span>;
};

const PreviewHarness: React.FC<{showFirst: boolean}> = ({showFirst}) => {
	return (
		<VariableHistoryProvider>
			{showFirst && <PreviewButton elementId="task-a" label="Task A" />}
			<PreviewButton elementId="task-b" label="Task B" />
			<PreviewLabel />
		</VariableHistoryProvider>
	);
};

describe('useVariableHistoryElementPreview', () => {
	it('should follow the latest hover or focus without moving keyboard focus', async () => {
		const screen = await render(<PreviewHarness showFirst={true} />);
		const first = screen.getByRole('button', {name: 'Task A'});
		const second = screen.getByRole('button', {name: 'Task B'});

		await userEvent.click(first);
		await expect.element(first).toHaveFocus();
		await userEvent.hover(second);
		await expect.element(screen.getByText('task-b')).toBeVisible();
		await expect.element(first).toHaveFocus();
		await userEvent.unhover(second);
		await expect.element(screen.getByText('task-a')).toBeVisible();

		await userEvent.hover(first);
		await userEvent.tab();
		await expect.element(second).toHaveFocus();
		await expect.element(screen.getByText('task-b')).toBeVisible();
	});

	it('should keep the active preview when another element unmounts', async () => {
		const screen = await render(<PreviewHarness showFirst={true} />);

		await expect.element(screen.getByText('none')).toBeVisible();
		await userEvent.hover(screen.getByRole('button', {name: 'Task A'}));
		await expect.element(screen.getByText('task-a')).toBeVisible();
		await userEvent.hover(screen.getByRole('button', {name: 'Task B'}));
		await expect.element(screen.getByText('task-b')).toBeVisible();
		await screen.rerender(<PreviewHarness showFirst={false} />);
		await expect.element(screen.getByText('task-b')).toBeVisible();
	});
});
