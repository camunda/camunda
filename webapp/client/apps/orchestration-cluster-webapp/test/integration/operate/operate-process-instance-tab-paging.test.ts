/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import {z} from 'zod';
import {test, expect} from '#/pw-modules/test-extend';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createIncident} from '#/shared-test-modules/api-mocks/incidents';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';
import {
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {variableRowName} from '#/shared-test-modules/variable-row';

const INSTANCE = createProcessInstance({processInstanceKey: '2251799813856035', hasIncident: true});
const PAGE_SIZE = 50;

test.beforeEach(({network}) => {
	network.use(...processInstanceHeaderHandlers(INSTANCE), ...processInstanceDiagramHandlers());
});

test.describe('Process instance tab paging', () => {
	test('should load more variables from the cursor when scrolling to the end of the list', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const firstPage = Array.from({length: PAGE_SIZE}, (_, index) =>
			createVariable({name: `var-${String(index).padStart(2, '0')}`, variableKey: `${index}`}),
		);
		network.use(
			mockQueryVariablesEndpoint({
				schema: z.object({page: z.object({after: z.literal('cursor-1')})}),
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createVariable({name: 'var-50', variableKey: '50'})],
						page: {totalItems: PAGE_SIZE + 1, hasMoreTotalItems: false, startCursor: null, endCursor: null},
					}),
				),
				failureResponse: HttpResponse.json(
					createPaginatedResponse({
						items: firstPage,
						page: {totalItems: PAGE_SIZE + 1, hasMoreTotalItems: true, startCursor: null, endCursor: 'cursor-1'},
					}),
				),
			}),
		);

		await operatePreviewProcessInstancePage.goto(INSTANCE.processInstanceKey, '/variables');
		await page.getByRole('row', {name: variableRowName('var-49')}).scrollIntoViewIfNeeded();

		await expect(page.getByRole('row', {name: variableRowName('var-50')})).toBeVisible();
	});

	test('should load the next page of incidents when scrolling to the end of the list', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const incident = (index: number) =>
			createIncident({
				incidentKey: `${index}`,
				processInstanceKey: INSTANCE.processInstanceKey,
				errorMessage: `Failure ${String(index).padStart(2, '0')}`,
			});
		const incidentsPage = (items: ReturnType<typeof incident>[]) =>
			HttpResponse.json(
				createPaginatedResponse({
					items,
					page: {totalItems: PAGE_SIZE + 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			);
		network.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				schema: z.object({page: z.object({from: z.literal(PAGE_SIZE)})}),
				successResponse: incidentsPage([incident(PAGE_SIZE)]),
				failureResponse: incidentsPage(Array.from({length: PAGE_SIZE}, (_, index) => incident(index))),
			}),
		);

		await operatePreviewProcessInstancePage.goto(INSTANCE.processInstanceKey, '/incidents');
		await page.getByRole('row').filter({hasText: 'Failure 49'}).scrollIntoViewIfNeeded();

		await expect(page.getByRole('row').filter({hasText: 'Failure 50'})).toBeVisible();
	});
});
