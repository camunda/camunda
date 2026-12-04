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
import {createBatchOperationItem} from '#/shared-test-modules/api-mocks/batch-operations';
import {StateCell} from './StateCell';

describe('<StateCell />', () => {
	it('should label a completed item', async () => {
		const screen = await render(<StateCell item={createBatchOperationItem({state: 'COMPLETED'})} />);

		await expect.element(screen.getByRole('status', {name: 'Item status: Completed'})).toBeVisible();
	});

	it('should label a failed item with an error message', async () => {
		const screen = await render(
			<StateCell item={createBatchOperationItem({state: 'FAILED', errorMessage: 'Something went wrong'})} />,
		);

		await expect.element(screen.getByRole('status', {name: 'Item status: Failed'})).toBeVisible();
	});

	it('should label a failed item without an error message', async () => {
		const screen = await render(<StateCell item={createBatchOperationItem({state: 'FAILED', errorMessage: null})} />);

		await expect.element(screen.getByRole('status', {name: 'Item status: Failed'})).toBeVisible();
	});
});
