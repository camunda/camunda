/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import {test, expect} from '#/pw-modules/test-extend';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createCallHierarchy} from '#/shared-test-modules/api-mocks/call-hierarchy';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';
import {
	mockGetProcessInstanceEndpoint,
	mockResolveProcessInstanceIncidentsEndpoint,
	mockCancelProcessInstanceEndpoint,
	mockDeleteProcessInstanceEndpoint,
	mockSuspendProcessInstanceEndpoint,
	mockResumeProcessInstanceEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';

test.describe('Process instance operations', () => {
	test('should retry, suspend, resume, and cancel from a direct tenant-aware instance URL', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({
			processInstanceKey: '2251799813691001',
			tenantId: 'tenant-a',
			hasIncident: true,
		});
		const key = instance.processInstanceKey;
		const action = (name: string) => page.getByRole('button', {name: `${name} Instance ${key}`});
		network.use(
			...processInstanceHeaderHandlers(instance),
			...processInstanceDiagramHandlers(),
			mockResolveProcessInstanceIncidentsEndpoint({
				successResponse: HttpResponse.json({batchOperationKey: 'retry-batch'}, {status: 202}),
			}),
		);

		await operatePreviewProcessInstancePage.goto(key, '/variables?tenantId=tenant-a&elementId=task-1');

		await expect(action('Retry')).toBeEnabled();

		await action('Retry').click();

		await expect(
			operatePreviewProcessInstancePage.notificationDismissButton('Incidents are scheduled for retry'),
		).toBeVisible();

		await operatePreviewProcessInstancePage.notificationDismissButton('Incidents are scheduled for retry').click();

		network.use(
			mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json({...instance, state: 'SUSPENDED'})}),
		);
		await action('Suspend').click();

		await expect(action('Resume')).toBeEnabled();
		await operatePreviewProcessInstancePage.notificationDismissButton('Instance suspended').click();

		network.use(
			mockResumeProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json({...instance, hasIncident: false})}),
		);
		await action('Resume').click();

		await expect(action('Suspend')).toBeEnabled();
		await expect(action('Retry')).toBeHidden();
		await expect(page).toHaveURL(
			new RegExp(`/operate/processes/${key}/variables\\?tenantId=tenant-a&elementId=task-1$`),
		);

		network.use(mockCancelProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}));
		await action('Cancel').click();
		await operatePreviewProcessInstancePage.confirmationDialog().getByRole('button', {name: 'Apply'}).click();

		await expect(page.getByText('Successful', {exact: true})).toBeVisible();
	});

	test('should delete a finished instance within a deployment prefix and replace its URL', async ({
		network,
		page,
		operatePreviewProcessInstancePage,
	}) => {
		const instance = createProcessInstance({
			processInstanceKey: '2251799813691002',
			state: 'COMPLETED',
			tenantId: 'tenant-a',
		});
		network.use(
			...processInstanceHeaderHandlers(instance),
			...processInstanceDiagramHandlers(),
			mockDeleteProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
		);
		await page.route('**/deployment/operate/processes/**', async (route) => {
			const response = await route.fetch();
			await route.fulfill({
				response,
				body: (await response.text()).replace('<html', '<html data-base-name="/deployment"'),
			});
		});

		await page.goto(`/deployment/operate/processes/${instance.processInstanceKey}/variables?tenantId=tenant-a`);
		await page.getByRole('button', {name: `Delete Instance ${instance.processInstanceKey}`}).click();
		await operatePreviewProcessInstancePage
			.confirmationDialog()
			.getByRole('button', {name: 'Delete', exact: true})
			.click();

		await expect(page).toHaveURL(/\/deployment\/operate\/processes\?active=true&incidents=true&suspended=true/);
	});

	test('should recover from an initial read failure with the retry button', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({processInstanceKey: '2251799813691003', tenantId: 'tenant-a'});
		const key = instance.processInstanceKey;
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());
		network.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const initialFailure = page.waitForResponse(
			(response) => response.url().endsWith(`/process-instances/${key}`) && response.status() === 500,
		);

		await operatePreviewProcessInstancePage.goto(key);
		await initialFailure;

		await expect(page.getByRole('heading', {name: 'Something went wrong'})).toBeVisible({timeout: 10_000});

		network.use(mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json(instance)}));
		await page.getByRole('button', {name: 'Try again'}).click();

		await expect(page.getByRole('button', {name: `Suspend Instance ${key}`})).toBeEnabled();
	});

	test('should point to the root instance when canceling a called instance', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({processInstanceKey: '2251799813691004', tenantId: 'tenant-a'});
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());
		network.use(
			mockGetProcessInstanceCallHierarchyEndpoint({
				successResponse: HttpResponse.json([createCallHierarchy({processInstanceKey: '2251799813691005'})]),
			}),
		);

		await operatePreviewProcessInstancePage.goto(instance.processInstanceKey);
		await page.getByRole('button', {name: `Cancel Instance ${instance.processInstanceKey}`}).click();

		await expect(
			page.getByRole('dialog', {name: 'Cancel Instance'}).getByRole('link', {name: '2251799813691005'}),
		).toHaveAttribute('href', '/operate/processes/2251799813691005');
		await expect(page.getByRole('button', {name: 'Apply'})).toBeHidden();
	});

	test('should hand an active instance to the migration wizard', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({
			processInstanceKey: '2251799813691006',
			processDefinitionKey: '123',
			processDefinitionId: 'my_simple_process',
			processDefinitionName: 'Invoice process',
			processDefinitionVersion: 1,
			tenantId: 'tenant-a',
		});
		const key = instance.processInstanceKey;
		network.use(
			...processInstanceHeaderHandlers(instance),
			...processInstanceDiagramHandlers(),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [1, 2].map((version) =>
							createProcessDefinition({
								processDefinitionId: 'my_simple_process',
								processDefinitionKey: String(122 + version),
								name: 'Invoice process',
								version,
								tenantId: 'tenant-a',
							}),
						),
					}),
				),
			}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		await operatePreviewProcessInstancePage.goto(key);
		await page.getByRole('button', {name: `Migrate Instance ${key}`}).click();
		await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();

		await expect(page.getByText('Migration step 1 - mapping elements')).toBeVisible();
		await expect(page).toHaveURL(
			/\/operate\/processes\?active=true&incidents=true&suspended=true&process=my_simple_process&version=1&tenantId=tenant-a$/,
		);
	});
});
