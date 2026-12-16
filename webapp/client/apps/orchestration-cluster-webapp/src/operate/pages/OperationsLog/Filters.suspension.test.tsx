/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {HttpResponse} from 'msw';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {mockQueryProcessDefinitionsEndpoint} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {operationsLogSearchSchema} from './operationsLog.schema';

storeSessionState('enabledFeatureFlags', ['processDefinitionSuspension']);
const {Filters} = await import('./Filters');
clearSessionState('enabledFeatureFlags');

const VERSION_1 = createProcessDefinition({
	processDefinitionId: 'invoice',
	processDefinitionKey: 'key-1',
	name: 'Invoice',
	version: 1,
});

describe('<Filters /> definition suspension', () => {
	beforeEach(() => {
		storeSessionState('clientConfig', createSystemConfiguration());
	});

	afterEach(() => {
		clearSessionState('clientConfig');
	});

	it('should mark deleted and suspended versions in the version filter', async ({worker}) => {
		worker.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({...VERSION_1, processDefinitionKey: 'key-3', version: 3}),
							createProcessDefinition({...VERSION_1, processDefinitionKey: 'key-2', version: 2, state: 'SUSPENDED'}),
							createProcessDefinition({...VERSION_1, state: 'DELETED'}),
						],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(
			() => (
				<div style={{height: '100vh'}}>
					<Filters search={operationsLogSearchSchema.parse({process: 'invoice', version: 3})} />
				</div>
			),
			{path: '/operate-carbon/operations-log'},
		);
		const versionField = screen.getByRole('combobox', {name: 'Version'});
		await expect.element(versionField).toBeEnabled();
		await userEvent.click(versionField);

		await expect.element(screen.getByRole('option', {name: '3', exact: true})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '2 (Suspended)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '1 (Deleted)'})).toBeVisible();
	});
});
