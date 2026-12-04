/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {render} from 'vitest-browser-react';
import {it} from '#/vitest-modules/test-extend';
import {ItemKeyCell} from './ItemKeyCell';

describe('<ItemKeyCell />', () => {
	it('should render the fallback text for the -1 key even when children are given', async () => {
		const screen = await render(
			<ItemKeyCell itemKey="-1" fallbackText="No incident">
				<a href="/incident">-1</a>
			</ItemKeyCell>,
		);

		await expect.element(screen.getByText('No incident')).toBeVisible();
		await expect.element(screen.getByRole('link')).not.toBeInTheDocument();
	});

	it('should render the plain key when there are no children', async () => {
		const screen = await render(<ItemKeyCell itemKey="2251799813685250" fallbackText="No incident" />);

		await expect.element(screen.getByText('2251799813685250')).toBeVisible();
		await expect.element(screen.getByText('No incident')).not.toBeInTheDocument();
	});

	it('should render the children instead of the plain key', async () => {
		const screen = await render(
			<ItemKeyCell itemKey="2251799813685250" fallbackText="No incident">
				<a href="/incident">Open incident</a>
			</ItemKeyCell>,
		);

		await expect.element(screen.getByRole('link', {name: 'Open incident'})).toBeVisible();
		await expect.element(screen.getByText('2251799813685250')).not.toBeInTheDocument();
	});
});
