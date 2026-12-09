/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockCurrentUserEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockLicenseEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createQueryProcessDefinitionsResponse} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';

test.beforeEach(({network}) => {
	network.use(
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
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse()),
		}),
	);
});

test.describe('DS migration flag', () => {
	test('should keep serving the Carbon Operate dashboard by default', async ({page}) => {
		await page.goto('/operate');

		await expect(page.getByRole('heading', {name: 'Dashboard'})).toBeVisible();
		await expect(page).toHaveURL(/\/operate$/);
	});

	test('should serve the DS Operate dashboard when the flag is enabled', async ({page}) => {
		await page.goto('/operate?enableDsMigration=true');

		await expect(page.getByRole('heading', {name: 'Dashboard'})).toBeVisible();
		await expect(page).toHaveURL(/\/operate-preview(\?|$)/);
	});

	test('should keep the DS Operate pages and their filters when the flag is enabled', async ({page}) => {
		await page.goto('/operate/processes?enableDsMigration=true&active=true');

		await expect(page.getByRole('heading', {name: 'Processes'})).toBeVisible();
		await expect(page).toHaveURL(/\/operate-preview\/processes\?.*active=true/);
	});

	test('should migrate legacy process filters when the flag is enabled', async ({page}) => {
		await page.goto(
			'/operate/processes?enableDsMigration=true&ids=1001&tenant=acme&processDefinitionId=orders&processDefinitionVersion=2',
		);

		await expect(page).toHaveURL(
			/\/operate-preview\/processes\?(?=.*processInstanceKey=(%22)?1001)(?=.*tenantId=acme)(?=.*process=orders)(?=.*version=2)(?!.*processDefinitionId)/,
		);
	});

	test('should keep the DS Operate pages across navigation after the flag was enabled', async ({page}) => {
		await page.goto('/operate?enableDsMigration=true');
		await expect(page).toHaveURL(/\/operate-preview(\?|$)/);

		await page.goto('/operate/processes');

		await expect(page).toHaveURL(/\/operate-preview\/processes/);
	});

	test('should return to the Carbon Operate dashboard when the flag is disabled again', async ({page}) => {
		await page.goto('/operate?enableDsMigration=true');
		await expect(page).toHaveURL(/\/operate-preview(\?|$)/);

		await page.goto('/operate?enableDsMigration=false');

		await expect(page).toHaveURL(/\/operate\?enableDsMigration=false$/);
		await expect(page.getByRole('heading', {name: 'Dashboard'})).toBeVisible();
	});
});
