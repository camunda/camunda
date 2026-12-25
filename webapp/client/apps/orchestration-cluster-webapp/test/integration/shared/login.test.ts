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
	mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint,
	mockGetIncidentProcessInstanceStatisticsByErrorEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockLicenseEndpoint,
	mockLoginEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createAnonymousCurrentUser, createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createQueryProcessDefinitionsResponse} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';

test.describe('redirect after login', () => {
	test.beforeEach(({network}) => {
		network.use(
			mockCurrentUserEndpoint({
				successResponse: new HttpResponse(null, {status: 401}),
			}),
			mockLoginEndpoint({
				successResponse: new HttpResponse(null, {status: 200}),
			}),
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
			}),
			mockLicenseEndpoint({
				successResponse: HttpResponse.json(createLicense()),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse()),
			}),
		);
	});

	const authenticate = () =>
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser()),
		});

	test('should redirect to the initial page on success', async ({network, page, loginPage}) => {
		network.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
			mockGetIncidentProcessInstanceStatisticsByErrorEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
			mockGetIncidentProcessInstanceStatisticsByDefinitionEndpoint({
				successResponse: HttpResponse.json(createPaginatedResponse()),
			}),
		);

		await loginPage.goto();
		await loginPage.fillCredentials('demo', 'demo');
		network.use(authenticate());
		await loginPage.submitButton.click();

		await expect(page).toHaveURL('/operate');
	});

	test('should redirect to the referrer page', async ({network, page, loginPage, operateProcessesPage}) => {
		await operateProcessesPage.goto('?active=true');
		await loginPage.fillCredentials('demo', 'demo');
		network.use(authenticate());
		await loginPage.submitButton.click();

		await expect(page).toHaveURL('/operate/processes?active=true');
		await expect(operateProcessesPage.filtersPanel).toBeVisible();
	});

	test('should honor an explicit redirect after login', async ({network, page, loginPage, operateProcessesPage}) => {
		await loginPage.goto('/operate/processes?active=true');
		await loginPage.fillCredentials('demo', 'demo');
		network.use(authenticate());
		await loginPage.submitButton.click();

		await expect(page).toHaveURL('/operate/processes?active=true');
		await expect(operateProcessesPage.filtersPanel).toBeVisible();
	});
});

test('should submit prefilled credentials without changing focus', async ({network, page, loginPage}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: new HttpResponse(null, {status: 401}),
		}),
		mockLoginEndpoint({
			successResponse: new HttpResponse(null, {status: 401}),
		}),
	);

	await loginPage.goto();

	await expect(loginPage.usernameInput).toBeFocused();
	await expect(loginPage.errorMessage).toHaveCount(0);

	await loginPage.simulateAutofill('demo', 'wrong-password');
	await expect(loginPage.usernameInput).toHaveValue('demo');
	await expect(loginPage.passwordInput).toHaveValue('wrong-password');
	await expect(loginPage.usernameInput).toBeFocused();
	await page.keyboard.press('Enter');

	await expect(loginPage.errorMessage).toContainText(/username and password do not match/i);
});

test('should show a generic error message', async ({network, loginPage}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: new HttpResponse(null, {status: 401}),
		}),
		mockLoginEndpoint({
			successResponse: new HttpResponse(null, {status: 500}),
		}),
	);

	await loginPage.goto();
	await loginPage.fillCredentials('demo', 'demo');
	await loginPage.submitButton.click();

	await expect(loginPage.errorMessage).toContainText(/couldn't verify credentials/i);
});

test('should show a loading state while the login form is submitting', async ({network, loginPage}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: new HttpResponse(null, {status: 401}),
		}),
		mockLoginEndpoint({
			successResponse: new HttpResponse(null, {status: 200}),
			delay: 500,
		}),
	);

	await loginPage.goto();
	await loginPage.fillCredentials('demo', 'demo');
	await loginPage.submitButton.click();

	await expect(loginPage.loadingButton).toBeVisible();
	await expect(loginPage.loadingButton).toBeDisabled();
});

test('should redirect to Operate login when the API answers with an anonymous user', async ({
	network,
	page,
	loginPage,
}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createAnonymousCurrentUser()),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({
			successResponse: HttpResponse.json(createLicense()),
		}),
	);

	await page.goto('/operate');

	await expect(page).toHaveURL('/operate/login');
	await expect(loginPage.usernameInput).toBeVisible();
});

test('should render the shared login form for Operate', async ({network, loginPage}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: new HttpResponse(null, {status: 401}),
		}),
	);

	await loginPage.goto();

	await expect(loginPage.operateTitle).toBeVisible();
	await expect(loginPage.showPasswordButton).toBeVisible();
});
