/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {HttpResponse} from 'msw';
import {
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';

storeSessionState('enabledFeatureFlags', ['processDefinitionSuspension']);
const {Processes} = await import('./Processes');
clearSessionState('enabledFeatureFlags');

function renderPage() {
	return renderWithRouter(
		() => <Processes process="order-process" active incidents suspended completed={false} canceled={false} />,
		{path: '/operate-carbon/processes'},
	);
}

describe('<Processes /> definition suspension', () => {
	beforeEach(() => {
		storeSessionState('clientConfig', createSystemConfiguration());
	});

	afterEach(() => {
		clearSessionState('clientConfig');
	});

	it('should mark suspended versions and the latest active version in the version filter', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								processDefinitionKey: 'key-3',
								version: 3,
								state: 'SUSPENDED',
							}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								processDefinitionKey: 'key-2',
								version: 2,
							}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								processDefinitionKey: 'key-1',
								version: 1,
							}),
						],
					}),
				),
			}),
		);

		const screen = await renderPage();
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));

		await expect.element(screen.getByRole('option', {name: '3 (Suspended)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '2 (Latest active)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '1', exact: true})).toBeVisible();
	});
});
