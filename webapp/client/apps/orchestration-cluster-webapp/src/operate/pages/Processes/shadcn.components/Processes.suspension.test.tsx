/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Suspense} from 'react';
import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {useSearch} from '@tanstack/react-router';
import {HttpResponse} from 'msw';
import type {ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryBatchOperationItemsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {processesSearchSchema} from '../processesFilter';

storeSessionState('enabledFeatureFlags', ['processDefinitionSuspension']);
const {Processes} = await import('./Processes');
clearSessionState('enabledFeatureFlags');

const PATH = '/operate-preview/processes';

function orderVersion(definition: Pick<ProcessDefinition, 'version'> & Partial<ProcessDefinition>) {
	return createProcessDefinition({
		processDefinitionId: 'order',
		processDefinitionKey: `order-${definition.version}-${definition.tenantId ?? '<default>'}`,
		name: 'Order',
		...definition,
	});
}

const Harness = () => {
	const search = processesSearchSchema.parse(useSearch({strict: false}));
	return (
		<div style={{height: '100vh'}}>
			<Suspense fallback={null}>
				<Processes search={search} />
			</Suspense>
		</div>
	);
};

describe('<Processes /> (design system) definition suspension', () => {
	beforeEach(() => {
		storeSessionState('clientConfig', createSystemConfiguration());
	});

	afterEach(() => {
		clearSessionState('clientConfig');
	});

	it.for([
		{
			name: 'deleted, suspended and latest active versions',
			items: [
				orderVersion({version: 3, state: 'SUSPENDED'}),
				orderVersion({version: 2}),
				orderVersion({version: 1, state: 'DELETED'}),
			],
			options: ['All versions', '3 (Suspended)', '2 (Latest active)', '1 (Deleted)'],
		},
		{
			name: 'an active highest version without a latest active marker',
			items: [orderVersion({version: 2}), orderVersion({version: 1, state: 'SUSPENDED'})],
			options: ['All versions', '2', '1 (Suspended)'],
		},
		{
			name: 'a single suspended version',
			items: [orderVersion({version: 1, state: 'SUSPENDED'})],
			options: ['All versions', '1 (Suspended)'],
		},
		{
			name: 'only deleted versions',
			items: [orderVersion({version: 2, state: 'DELETED'}), orderVersion({version: 1, state: 'DELETED'})],
			options: ['All versions', '2 (Deleted)', '1 (Deleted)'],
		},
		{
			name: 'a version suspended in only one tenant',
			items: [
				orderVersion({version: 2, state: 'SUSPENDED', tenantId: 'tenant-a'}),
				orderVersion({version: 2, tenantId: 'tenant-b'}),
				orderVersion({version: 1}),
			],
			options: ['All versions', '2', '1'],
		},
	])('should label $name in the version filter', async ({items, options}, {worker}) => {
		worker.use(
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
			}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
			}),
			mockQueryBatchOperationItemsEndpoint({
				successResponse: HttpResponse.json({items: [], page: {totalItems: 0}}),
			}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderWithRouter(Harness, {path: PATH, initialEntry: `${PATH}?process=order`});
		await userEvent.click(screen.getByLabelText('Version'));

		await expect.element(screen.getByRole('option')).toHaveLength(options.length);
		for (const [index, option] of options.entries()) {
			await expect.element(screen.getByRole('option').nth(index)).toHaveTextContent(option);
		}
	});
});
