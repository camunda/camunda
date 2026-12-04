/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import i18n from 'i18next';
import {afterEach, describe, expect} from 'vitest';
import {render} from 'vitest-browser-react';
import type {BatchOperationState} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {BatchStateIndicator} from './BatchStateIndicator';

describe('<BatchStateIndicator />', () => {
	afterEach(async () => {
		await i18n.changeLanguage('en');
	});

	it('should expose a batch-operation-specific status label by default', async () => {
		const screen = await render(<BatchStateIndicator state="COMPLETED" />);

		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Completed'})).toBeVisible();
	});

	it('should expose an item-specific status label when used for item states', async () => {
		const screen = await render(<BatchStateIndicator state="FAILED" ariaLabelPrefix="Item status" />);

		await expect.element(screen.getByRole('status', {name: 'Item status: Failed'})).toBeVisible();
	});

	it('should fall back to the raw state for a state the client does not know', async () => {
		const screen = await render(<BatchStateIndicator state={'ROLLED_BACK' as BatchOperationState} />);

		await expect
			.element(screen.getByRole('status', {name: 'Batch operation status: ROLLED_BACK'}))
			.toHaveTextContent('ROLLED_BACK');
	});

	it('should follow a language change', async () => {
		const screen = await render(<BatchStateIndicator state="COMPLETED" />);
		await expect.element(screen.getByRole('status', {name: 'Batch operation status: Completed'})).toBeVisible();

		await i18n.changeLanguage('de');

		await expect.element(screen.getByRole('status', {name: 'Status des Stapelvorgangs: Abgeschlossen'})).toBeVisible();
		await expect.element(screen.getByText('Abgeschlossen')).toBeVisible();
	});
});
