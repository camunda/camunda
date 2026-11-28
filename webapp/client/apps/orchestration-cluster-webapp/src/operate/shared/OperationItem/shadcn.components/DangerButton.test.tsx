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
import {it} from '#/vitest-modules/test-extend';
import {DangerButton} from './DangerButton';

describe('<DangerButton />', () => {
	it('should render the destructive delete button with translated text', async () => {
		const screen = await render(<DangerButton type="DELETE" onClick={vi.fn()} title="Delete Instance 123" />);

		const button = screen.getByRole('button', {name: 'Delete Instance 123', exact: true});

		await expect.element(button).toBeVisible();
		await expect.element(screen.getByText('Delete', {exact: true})).toBeVisible();
	});

	it('should include both the custom visible label and the title in the accessible name', async () => {
		const screen = await render(
			<DangerButton
				type="DELETE"
				onClick={vi.fn()}
				title='DRD "Orders" und alle Instanzen löschen'
				label="DRD löschen"
			/>,
		);

		const button = screen.getByRole('button', {
			name: 'DRD löschen. DRD "Orders" und alle Instanzen löschen',
			exact: true,
		});

		await expect.element(button).toBeVisible();
		await expect.element(button).toHaveAttribute('title', 'DRD "Orders" und alle Instanzen löschen');
	});

	it('should prefix the default label when the title does not contain it', async () => {
		const screen = await render(
			<DangerButton
				type="DELETE"
				onClick={vi.fn()}
				title="Only definitions without running instances can be deleted."
			/>,
		);

		await expect
			.element(
				screen.getByRole('button', {
					name: 'Delete. Only definitions without running instances can be deleted.',
					exact: true,
				}),
			)
			.toBeVisible();
	});

	it('should execute the delete action when clicked', async () => {
		const onClick = vi.fn();
		const screen = await render(<DangerButton type="DELETE" onClick={onClick} title="Delete Instance 123" />);

		await userEvent.click(screen.getByRole('button', {name: 'Delete Instance 123', exact: true}));

		expect(onClick).toHaveBeenCalledOnce();
	});

	it('should preserve the disabled state', async () => {
		const screen = await render(<DangerButton type="DELETE" onClick={vi.fn()} title="Delete Instance 123" disabled />);

		const button = screen.getByRole('button', {name: 'Delete Instance 123', exact: true});

		await expect.element(button).toBeDisabled();
	});

	it('should render an icon-only button without the text label', async () => {
		const screen = await render(
			<DangerButton type="DELETE" onClick={vi.fn()} title="Delete Instance 123" isIconOnly />,
		);

		await expect.element(screen.getByRole('button', {name: 'Delete Instance 123', exact: true})).toBeVisible();
		await expect.element(screen.getByText('Delete', {exact: true})).not.toBeInTheDocument();
	});

	it('should render the label as part of the accessible button when the label is responsive', async () => {
		const screen = await render(
			<DangerButton type="DELETE" onClick={vi.fn()} title="Delete Instance 123" hasResponsiveLabel />,
		);

		const button = screen.getByRole('button', {name: 'Delete Instance 123', exact: true});

		await expect.element(button).toHaveAttribute('title', 'Delete Instance 123');
		await expect.element(screen.getByText('Delete', {exact: true})).toBeInTheDocument();
	});
});
