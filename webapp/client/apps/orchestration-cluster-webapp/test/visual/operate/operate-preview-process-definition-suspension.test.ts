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
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockLicenseEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryBatchOperationItemsEndpoint,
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
	state: 'DELETED',
} satisfies ProcessDefinition;

test.beforeEach(({network}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({successResponse: HttpResponse.json(createLicense())}),
		mockQueryProcessDefinitionsEndpoint({
			schema: queryProcessDefinitionsRequestBodySchema.refine(({filter}) => filter?.state !== 'DRAINING'),
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({items: [VERSION_3, VERSION_2, VERSION_1]}),
			),
			failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: []})),
		}),
		mockQueryBatchOperationItemsEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: []})),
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

test('should match the diagram panel header snapshot of a suspended version', async ({
	operatePreviewProcessesPage,
	page,
}) => {
	await operatePreviewProcessesPage.goto(`?active=true&process=order-process&version=3&${FLAG}`);
	await expect(operatePreviewProcessesPage.suspendedBadge).toBeVisible();
	await expect(operatePreviewProcessesPage.resumeDefinitionButton('Order Process - Version 3')).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(operatePreviewProcessesPage.diagramHeader).toHaveScreenshot();
});

test('should match the diagram panel header snapshot of an active version', async ({
	operatePreviewProcessesPage,
	page,
}) => {
	await operatePreviewProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	await expect(operatePreviewProcessesPage.suspendDefinitionButton('Order Process - Version 2')).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(operatePreviewProcessesPage.diagramHeader).toHaveScreenshot();
});

test('should match the suspension dialog snapshots', async ({operatePreviewProcessesPage, page}) => {
	await operatePreviewProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	await operatePreviewProcessesPage.suspendDefinitionButton('Order Process - Version 2').click();

	await test.step('capture the dialog with the running instances left out', async () => {
		await expect(operatePreviewProcessesPage.suspendInstancesCheckbox).not.toBeChecked();

		await movePointerAwayFromNavigation(page);
		await expect(operatePreviewProcessesPage.suspensionDialog).toHaveScreenshot(
			'should-match-the-suspension-dialog-snapshot-1.png',
		);
	});

	await test.step('capture the dialog including the running instances', async () => {
		await operatePreviewProcessesPage.includeRunningInstancesInSuspension();
		await expect(operatePreviewProcessesPage.suspendInstancesCheckbox).toBeChecked();

		await movePointerAwayFromNavigation(page);
		await expect(operatePreviewProcessesPage.suspensionDialog).toHaveScreenshot(
			'should-match-the-suspension-dialog-snapshot-including-the-running-instances-1.png',
		);
	});
});

test('should match the processes version filter snapshot with suspended, latest active and deleted versions', async ({
	operatePreviewProcessesPage,
	page,
}) => {
	await operatePreviewProcessesPage.goto(`?active=true&process=order-process&version=2&${FLAG}`);
	await operatePreviewProcessesPage.versionCombobox.click();
	await expect(operatePreviewProcessesPage.versionOption('3 (Suspended)')).toBeVisible();
	await expect(operatePreviewProcessesPage.versionOption('2 (Latest active)')).toBeVisible();
	await expect(operatePreviewProcessesPage.versionOption('1 (Deleted)')).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(operatePreviewProcessesPage.versionOptions).toHaveScreenshot();
});

test('should match the operations log version filter snapshot with suspended and deleted versions', async ({
	operatePreviewOperationsLogPage,
	page,
}) => {
	await operatePreviewOperationsLogPage.goto(`?process=order-process&version=2&${FLAG}`);
	await expect(operatePreviewOperationsLogPage.versionCombobox).toBeEnabled();
	await operatePreviewOperationsLogPage.versionCombobox.click();
	await expect(operatePreviewOperationsLogPage.versionOption('3 (Suspended)')).toBeVisible();
	await expect(operatePreviewOperationsLogPage.versionOption('1 (Deleted)')).toBeVisible();

	await movePointerAwayFromNavigation(page);
	await expect(operatePreviewOperationsLogPage.versionOptions).toHaveScreenshot();
});
