/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {subHours} from 'date-fns';
import {
	mockCreateDecisionInstancesDeletionBatchOperationEndpoint,
	mockCurrentUserEndpoint,
	mockGetDecisionDefinitionXmlEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockLicenseEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryDecisionInstancesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {DMN_XML} from '#/shared-test-modules/api-mocks/decision-definition-xmls';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {
	createDecisionDefinition,
	createQueryDecisionDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/decision-definitions';
import {
	createDecisionInstance,
	createQueryDecisionInstancesResponse,
} from '#/shared-test-modules/api-mocks/decision-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';

const defaultOperatePreviewDecisionsHandlers = [
	mockCurrentUserEndpoint({
		successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
	}),
	mockSystemConfigurationEndpoint({
		successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
	}),
	mockLicenseEndpoint({
		successResponse: HttpResponse.json(createLicense()),
	}),
	mockGetProcessDefinitionInstanceStatisticsEndpoint({
		successResponse: HttpResponse.json(createPaginatedResponse()),
	}),
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
		successResponse: HttpResponse.json(createPaginatedResponse()),
	}),
	mockQueryDecisionDefinitionsEndpoint({
		successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse()),
	}),
];

export {defaultOperatePreviewDecisionsHandlers};

test.use({handlers: [defaultOperatePreviewDecisionsHandlers, {scope: 'test'}]});

test.describe('Operate Decisions DS (/operate/decisions)', () => {
	test('should render the placeholder shell', async ({network, operateDecisionsPage, page}) => {
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
		);
		await operateDecisionsPage.goto();

		await expect(operateDecisionsPage.heading).toBeAttached();
		await expect(page).toHaveTitle('Operate: Decision Instances');
		await expect(operateDecisionsPage.moreFiltersButton).toBeVisible();
		await expect(operateDecisionsPage.decisionPanel).toBeVisible();
		await expect(operateDecisionsPage.decisionPanelPlaceholder).toBeVisible();
		await expect(operateDecisionsPage.versionPlaceholder).toBeVisible();
		await expect(operateDecisionsPage.instancesTable).toBeVisible();
	});

	test('should clear a stale decision selection from the URL and notify', async ({
		network,
		operateDecisionsPage,
		page,
	}) => {
		network.use(
			mockQueryDecisionDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse({items: []})),
			}),
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
		);
		await operateDecisionsPage.goto('?evaluated=true&failed=true&decisionDefinitionId=missing');

		await expect(page).not.toHaveURL(/decisionDefinitionId/);
		await expect(page.getByText("Couldn't find the decision", {exact: true})).toBeVisible();
		await expect(operateDecisionsPage.decisionPanelPlaceholder).toBeVisible();
	});

	test('should offer deleting the selected decision definition version', async ({network, operateDecisionsPage}) => {
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
			mockQueryDecisionDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [
							createDecisionDefinition({name: 'Invoice Classification', decisionDefinitionId: 'invoice', version: 1}),
						],
					}),
				),
			}),
		);
		await operateDecisionsPage.goto('?decisionDefinitionId=invoice&decisionDefinitionVersion=1');

		await expect(operateDecisionsPage.deleteDefinitionButton).toBeVisible();
	});

	test('should delete the selected decision instances in bulk', async ({network, operateDecisionsPage, page}) => {
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [
							createDecisionInstance({decisionEvaluationInstanceKey: '111'}),
							createDecisionInstance({decisionEvaluationInstanceKey: '222'}),
						],
					}),
				),
			}),
			mockCreateDecisionInstancesDeletionBatchOperationEndpoint({
				successResponse: HttpResponse.json({
					batchOperationKey: 'batch-1',
					batchOperationType: 'DELETE_DECISION_INSTANCE',
				}),
			}),
		);
		await operateDecisionsPage.goto('?evaluated=true&failed=true');

		await operateDecisionsPage.instancesTable.getByRole('checkbox').nth(1).check({force: true});
		await page.getByRole('button', {name: 'Delete', exact: true}).click();
		const deletionRequest = page.waitForRequest(
			(request) => request.method() === 'POST' && request.url().includes('decision-instances/deletion'),
		);
		await operateDecisionsPage.deleteConfirmationDialog.getByRole('button', {name: 'Delete', exact: true}).click();

		await expect(page.getByText(/The batch operation .* has been started/)).toBeVisible();
		expect((await deletionRequest).postDataJSON()).toMatchObject({
			filter: {decisionEvaluationInstanceKey: {$in: ['111']}},
		});
	});

	test('should filter the instances by the evaluation date range', async ({
		network,
		operateDecisionsPage,
		page,
		enableOperateDesignSystem,
	}) => {
		test.skip(
			!enableOperateDesignSystem,
			'Last 24 hours preset in the evaluation date range popover exists only in the DS decisions filter',
		);
		const fixedTime = new Date('2026-10-14T12:00:00.000Z');
		const expectedRequestFrom = subHours(fixedTime, 24).toISOString();
		const expectedRequestTo = fixedTime.toISOString();
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
		);
		await page.clock.setFixedTime(fixedTime);
		await operateDecisionsPage.goto('?evaluated=true&failed=true');
		await operateDecisionsPage.moreFiltersButton.click();
		await page.getByRole('menuitem', {name: 'Evaluation date range'}).click();

		const filteredRequest = page.waitForRequest(
			(request) =>
				request.method() === 'POST' &&
				request.url().includes('decision-instances/search') &&
				request.postDataJSON()?.filter?.evaluationDate !== undefined,
		);
		await page
			.getByRole('group', {name: 'Evaluation date range'})
			.getByRole('button', {name: /^Evaluation date range/})
			.click();
		await page.getByRole('button', {name: 'Last 24 hours'}).click();
		await page.getByRole('button', {name: 'Apply'}).click();

		const {$gt, $lt} = (await filteredRequest).postDataJSON().filter.evaluationDate;
		expect($gt).toBe(expectedRequestFrom);
		expect($lt).toBe(expectedRequestTo);
		const searchParams = new URL(page.url()).searchParams;
		expect(new Date(searchParams.get('evaluationDateFrom') ?? '').toISOString()).toBe(expectedRequestFrom);
		expect(new Date(searchParams.get('evaluationDateTo') ?? '').toISOString()).toBe(expectedRequestTo);
	});

	test('should collapse and expand the filter sidebar', async ({network, operateDecisionsPage, page}) => {
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
		);
		await operateDecisionsPage.goto('?evaluated=true&failed=true');

		await page.getByRole('button', {name: 'Collapse Filter'}).click();
		await expect(page.getByRole('button', {name: 'Expand Filter'})).toBeVisible();
		await expect(page.getByRole('button', {name: 'Collapse Filter'})).toBeHidden();

		await page.getByRole('button', {name: 'Expand Filter'}).click();
		await expect(page.getByRole('button', {name: 'Collapse Filter'})).toBeVisible();
		await expect(page.getByRole('button', {name: 'Expand Filter'})).toBeHidden();
	});

	test('should sort the instances by evaluation date', async ({network, operateDecisionsPage, page}) => {
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [createDecisionInstance({decisionEvaluationInstanceKey: '111'})],
					}),
				),
			}),
		);
		await operateDecisionsPage.goto('?evaluated=true&failed=true');
		await expect(operateDecisionsPage.instancesTable).toBeVisible();

		const sortRequest = page.waitForRequest(
			(request) =>
				request.method() === 'POST' &&
				request.url().includes('decision-instances/search') &&
				JSON.stringify(request.postDataJSON()?.sort) === JSON.stringify([{field: 'evaluationDate', order: 'ASC'}]),
		);
		await operateDecisionsPage.instancesTable.getByRole('button', {name: 'Evaluation date'}).click();

		await sortRequest;
	});

	test('should load the next page when scrolling to the end of the instances table', async ({
		network,
		operateDecisionsPage,
		page,
	}) => {
		const firstPage = Array.from({length: 50}, (_, index) =>
			createDecisionInstance({decisionEvaluationInstanceKey: `first-${index}`}),
		);
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({items: firstPage, page: {totalItems: 120}}),
				),
			}),
		);
		await operateDecisionsPage.goto('?evaluated=true&failed=true');
		await expect(operateDecisionsPage.instancesTable).toBeVisible();

		const nextPageRequest = page.waitForRequest(
			(request) =>
				request.method() === 'POST' &&
				request.url().includes('decision-instances/search') &&
				request.postDataJSON()?.page?.from === 50,
		);
		await operateDecisionsPage.instancesTable.getByRole('row').last().scrollIntoViewIfNeeded();
		await operateDecisionsPage.instancesTable.hover();
		await page.mouse.wheel(0, 100000);

		await nextPageRequest;
	});

	test('should render the decision viewer in dark mode', async ({network, operateDecisionsPage, page}) => {
		await page.emulateMedia({colorScheme: 'dark'});
		network.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
			mockQueryDecisionDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [
							createDecisionDefinition({name: 'Invoice Classification', decisionDefinitionId: 'invoice', version: 1}),
						],
					}),
				),
			}),
		);
		await operateDecisionsPage.goto('?decisionDefinitionId=invoice&decisionDefinitionVersion=1');

		await expect(operateDecisionsPage.decisionViewer).toBeVisible();
		await expect(operateDecisionsPage.decisionViewer.getByText('Invoice Amount')).toBeVisible();
	});
});
