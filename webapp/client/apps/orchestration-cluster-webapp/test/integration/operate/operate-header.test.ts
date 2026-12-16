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
	mockLogoutEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';

const currentUserMock = createCurrentUser();

test.beforeEach(({network}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(currentUserMock),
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
	);
});

test.describe('user menu', () => {
	test('should show the settings menu as the last header control with the user name and email', async ({
		operateDashboardPage,
		page,
	}) => {
		await operateDashboardPage.goto();

		const {userMenuButton, infoSidebarToggle} = operateDashboardPage.header;

		await test.step('render the user menu as the last header control', async () => {
			await expect(userMenuButton).toHaveAccessibleName(
				operateDashboardPage.header.userMenuAccessibleName(currentUserMock.displayName ?? ''),
			);

			await infoSidebarToggle.focus();
			await page.keyboard.press('Tab');
			await expect(userMenuButton).toBeFocused();
		});

		await test.step('open the menu and show the user details', async () => {
			await operateDashboardPage.header.openUserMenu();

			await expect(operateDashboardPage.header.menu).toBeVisible();
			await expect(operateDashboardPage.header.getMenuText(currentUserMock.displayName ?? '')).toBeVisible();
			await expect(operateDashboardPage.header.getMenuText(currentUserMock.email ?? '')).toBeVisible();
		});
	});

	test('should return focus to the user menu button when the menu opened with the mouse is closed with Escape', async ({
		operateDashboardPage,
		page,
	}) => {
		await operateDashboardPage.goto();
		await operateDashboardPage.header.openUserMenu();
		await expect(operateDashboardPage.header.menu).toBeVisible();

		await page.keyboard.press('Escape');

		await expect(operateDashboardPage.header.menu).toBeHidden();
		await expect(operateDashboardPage.header.userMenuButton).toBeFocused();
	});
});

test.describe('logout', () => {
	test('should redirect to the Operate login after clicking log out', async ({network, operateDashboardPage, page}) => {
		network.use(
			mockLogoutEndpoint({
				successResponse: new HttpResponse(null, {status: 204}),
			}),
		);

		await operateDashboardPage.goto();
		await operateDashboardPage.header.openUserMenu();

		network.use(
			mockCurrentUserEndpoint({
				successResponse: new HttpResponse(null, {status: 401}),
			}),
		);

		await operateDashboardPage.header.logoutMenuItem.click();

		const logoutNotification = operateDashboardPage.header.notifications.getByToastTitle('Log Out');
		await expect(logoutNotification).toBeVisible();
		await expect(logoutNotification).toContainText('You are being logged out...');
		await expect(logoutNotification).toContainText('Just now');

		await expect(page).toHaveURL('/operate/login');
	});

	test('should not offer log out when the authentication does not support it', async ({
		network,
		operateDashboardPage,
	}) => {
		network.use(
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(
					createSystemConfiguration({
						components: {active: ['operate']},
						authentication: {canLogout: false, isLoginDelegated: true, isCamundaGroupsEnabled: true},
					}),
				),
			}),
		);

		await operateDashboardPage.goto();
		await operateDashboardPage.header.openUserMenu();

		await expect(operateDashboardPage.header.menu).toBeVisible();
		await expect(operateDashboardPage.header.logoutMenuItem).toBeHidden();
	});
});

test.describe('skip link', () => {
	test('should move focus to the main content without leaving the page', async ({operateDashboardPage, page}) => {
		await operateDashboardPage.goto();
		await expect(page.getByRole('main')).toBeVisible();

		await page.keyboard.press('Tab');
		await expect(page.getByRole('link', {name: 'Skip to main content'})).toBeFocused();
		await page.keyboard.press('Enter');

		await expect(page.getByRole('main')).toBeFocused();
		await expect(page).toHaveURL(/\/operate$/);
	});

	test('should move focus to the not found page content', async ({page}) => {
		await page.goto('/operate/unknown-page');
		await expect(page.getByRole('main')).toBeVisible();

		await page.keyboard.press('Tab');
		await expect(page.getByRole('link', {name: 'Skip to main content'})).toBeFocused();
		await page.keyboard.press('Enter');

		await expect(page.getByRole('main')).toBeFocused();
		await expect(page).toHaveURL(/\/operate\/unknown-page$/);
	});
});

test.describe('unknown route', () => {
	test('should keep the Operate tab title on the not found page', async ({page}) => {
		await page.goto('/operate/unknown-page');

		await expect(page.getByRole('heading', {name: '404 - Page not found'})).toBeVisible();
		await expect(page).toHaveTitle('Operate - Camunda');
	});
});
