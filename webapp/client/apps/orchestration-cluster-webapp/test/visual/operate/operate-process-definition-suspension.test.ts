/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {queryProcessDefinitionsRequestBodySchema, type ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockCurrentUserEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockLicenseEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {createQueryDecisionDefinitionsResponse} from '#/shared-test-modules/api-mocks/decision-definitions';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {movePointerAwayFromNavigation} from './movePointerAwayFromNavigation';

const FLAG = 'enableProcessDefinitionSuspension=true';
const INCLUDE_INSTANCES = 'Also suspend the running process instances of this version';
const VERSION_3 = createProcessDefinition({
	name: 'Order Process',
	processDefinitionId: 'order-process',
	processDefinitionKey: '2251799813685333',
	version: 3,
	state: 'SUSPENDED',
});
const VERSION_2 = {
	...VERSION_3,
	processDefinitionKey: '2251799813685222',
	version: 2,
	state: 'ACTIVE',
} satisfies ProcessDefinition;
const VERSION_1 = {
	...VERSION_3,
	processDefinitionKey: '2251799813685111',
	version: 1,
	state: 'ACTIVE',
} satisfies ProcessDefinition;

test.beforeEach(({network}) => {
	network.use(
		mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({successResponse: HttpResponse.json(createLicense())}),
		mockGetProcessDefinitionInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse()),
		}),
		mockQueryProcessDefinitionsEndpoint({
			schema: queryProcessDefinitionsRequestBodySchema.refine(({filter}) => filter?.state !== 'DRAINING'),
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({items: [VERSION_3, VERSION_2, VERSION_1]}),
			),
			failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse()),
		}),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
		}),
		mockQueryDecisionDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse()),
		}),
		mockQueryAuditLogsEndpoint({successResponse: HttpResponse.json(createQueryAuditLogsResponse())}),
	);
});

test('should match the diagram panel header snapshot of a suspended version', async ({operateProcessesPage, page}) => {
	await operateProcessesPage.goto(`?active=true&process=order-process&version=3&${FLAG}`);
	const panel = page.getByRole('region', {name: 'Diagram Panel'});
	await expect(
		panel.getByRole('button', {name: 'Resume Process Definition "Order Process - Version 3"'}),
	).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(panel.locator('header')).toHaveScreenshot();
});

test('should match the diagram panel header snapshot of an active version', async ({operateProcessesPage, page}) => {
	await operateProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	const panel = page.getByRole('region', {name: 'Diagram Panel'});
	await expect(
		panel.getByRole('button', {name: 'Suspend Process Definition "Order Process - Version 2"'}),
	).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(panel.locator('header')).toHaveScreenshot();
});

test('should match the suspension modal snapshot', async ({operateProcessesPage, page}) => {
	await operateProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	await page.getByRole('button', {name: 'Suspend Process Definition "Order Process - Version 2"'}).click();
	const dialog = page.getByRole('dialog', {name: 'Suspend Process Definition'});
	await expect(dialog.getByRole('checkbox', {name: INCLUDE_INSTANCES})).not.toBeChecked();

	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the suspension modal snapshot including the running instances', async ({
	operateProcessesPage,
	page,
}) => {
	await operateProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	await page.getByRole('button', {name: 'Suspend Process Definition "Order Process - Version 2"'}).click();
	const dialog = page.getByRole('dialog', {name: 'Suspend Process Definition'});
	await dialog.getByText(INCLUDE_INSTANCES).click();
	await expect(dialog.getByRole('checkbox', {name: INCLUDE_INSTANCES})).toBeChecked();

	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the processes version filter snapshot with suspended and latest active versions', async ({
	operateProcessesPage,
	page,
}) => {
	await operateProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	await operateProcessesPage.versionCombobox.click();
	await expect(page.getByRole('option', {name: '3 (Suspended)'})).toBeVisible();
	await expect(page.getByRole('option', {name: '2 (Latest active)'})).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(operateProcessesPage.filtersPanel).toHaveScreenshot();
});

test('should match the operations log version filter snapshot with a suspended version', async ({
	operateOperationsLogPage,
	page,
}) => {
	await operateOperationsLogPage.goto(`?process=order-process&version=2&${FLAG}`);
	const versionFilter = page.getByRole('combobox', {name: 'Version'});
	await expect(versionFilter).toBeEnabled();
	await versionFilter.click();
	await expect(page.getByRole('option', {name: '3 (Suspended)'})).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});
