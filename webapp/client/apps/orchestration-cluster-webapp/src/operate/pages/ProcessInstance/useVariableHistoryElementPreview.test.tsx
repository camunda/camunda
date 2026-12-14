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

const PreviewHarness: React.FC<{showFirst: boolean; showSecond: boolean}> = ({showFirst, showSecond}) => {
	return (
		<VariableHistoryProvider>
			{showFirst && <PreviewButton elementId="task-a" label="Task A" />}
			{showSecond && <PreviewButton elementId="task-b" label="Task B" />}
			<PreviewLabel />
		</VariableHistoryProvider>
	);
};

describe('useVariableHistoryElementPreview', () => {
	it('should follow the latest hover or focus without moving keyboard focus', async () => {
		const screen = await render(<PreviewHarness showFirst={true} showSecond={true} />);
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

	it('should keep the focused preview when an element before it unmounts', async () => {
		const screen = await render(<PreviewHarness showFirst={true} showSecond={true} />);

		await userEvent.tab();
		await userEvent.tab();
		await expect.element(screen.getByRole('button', {name: 'Task B'})).toHaveFocus();
		await expect.element(screen.getByText('task-b')).toBeVisible();
		await screen.rerender(<PreviewHarness showFirst={false} showSecond={true} />);
		await expect.element(screen.getByRole('button', {name: 'Task A'})).not.toBeInTheDocument();
		await expect.element(screen.getByText('task-b')).toBeVisible();
	});

	it('should keep the hovered preview when an element after it unmounts', async () => {
		const screen = await render(<PreviewHarness showFirst={true} showSecond={true} />);

		await userEvent.hover(screen.getByRole('button', {name: 'Task A'}));
		await expect.element(screen.getByText('task-a')).toBeVisible();
		await screen.rerender(<PreviewHarness showFirst={true} showSecond={false} />);
		await expect.element(screen.getByRole('button', {name: 'Task B'})).not.toBeInTheDocument();
		await expect.element(screen.getByText('task-a')).toBeVisible();
	});
});
