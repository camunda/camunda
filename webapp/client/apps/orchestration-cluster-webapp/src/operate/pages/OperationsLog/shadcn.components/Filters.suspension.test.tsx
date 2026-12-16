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
import {useSearch} from '@tanstack/react-router';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockCurrentUserEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {createQueryDecisionDefinitionsResponse} from '#/shared-test-modules/api-mocks/decision-definitions';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {operationsLogSearchSchema} from '../operationsLog.schema';

storeSessionState('enabledFeatureFlags', ['processDefinitionSuspension']);
const {OperationsLog} = await import('./OperationsLog');
clearSessionState('enabledFeatureFlags');

const VERSION_1 = createProcessDefinition({
	processDefinitionId: 'invoice',
	processDefinitionKey: 'key-1',
	name: 'Invoice',
	version: 1,
});

function OperationsLogFromUrl() {
	const search = useSearch({strict: false});
	return (
		<div className="h-screen">
			<OperationsLog {...operationsLogSearchSchema.parse(search)} />
		</div>
	);
}

describe('Operations Log (design system) definition suspension', () => {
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
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
			mockQueryDecisionDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse()),
			}),
			mockQueryAuditLogsEndpoint({successResponse: HttpResponse.json(createQueryAuditLogsResponse())}),
		);

		const screen = await renderWithRouter(OperationsLogFromUrl, {
			path: '/operate-preview/operations-log',
			initialEntry: '/operate-preview/operations-log?process=invoice&version=3',
		});
		const versionField = screen.getByRole('combobox', {name: 'Version'});
		await expect.element(versionField).toBeEnabled();
		await userEvent.click(versionField);

		await expect.element(screen.getByRole('option', {name: '3', exact: true})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '2 (Suspended)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '1 (Deleted)'})).toBeVisible();
	});
});
