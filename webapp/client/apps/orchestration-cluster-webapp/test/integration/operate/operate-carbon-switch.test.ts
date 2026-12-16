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
	mockLicenseEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockQueryDecisionInstancesEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createQueryDecisionDefinitionsResponse} from '#/shared-test-modules/api-mocks/decision-definitions';
import {createQueryDecisionInstancesResponse} from '#/shared-test-modules/api-mocks/decision-instances';
import {createQueryProcessDefinitionsResponse} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';

test.use({
	handlers: [
		[
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
			}),
			mockSystemConfigurationEndpoint({
				successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
			}),
			mockLicenseEndpoint({successResponse: HttpResponse.json(createLicense())}),
			mockQueryDecisionDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse()),
			}),
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryDecisionInstancesResponse()),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			}),
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [],
						page: {totalItems: 0, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryProcessInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryProcessInstancesResponse()),
			}),
		],
		{scope: 'test'},
	],
});

const CARBON_CLASS_SELECTOR = '[class*="cds--"]';

test.describe('Operate Carbon default', () => {
	test.use({enableOperateDesignSystem: false});

	test('should serve Carbon at /operate/decisions when the flag is unset', async ({page}) => {
		// given
		// when
		await page.goto('/operate/decisions');

		// then
		await expect(page).toHaveTitle('Operate: Decision Instances');
		await expect(page.locator(CARBON_CLASS_SELECTOR).first()).toBeAttached();
		expect(new URL(page.url()).pathname).toBe('/operate/decisions');
	});

	test('should keep /operate URLs and Carbon for a deep link with search params', async ({page}) => {
		// given
		// when
		await page.goto('/operate/decisions?evaluated=true&failed=false');
		await page.reload();

		// then
		await expect(page).toHaveTitle('Operate: Decision Instances');
		await expect(page.locator(CARBON_CLASS_SELECTOR).first()).toBeAttached();
		const url = new URL(page.url());
		expect(url.pathname).toBe('/operate/decisions');
		expect(url.searchParams.get('evaluated')).toBe('true');
	});

	test('should redirect an expired session to the login page with a public /operate redirect', async ({
		page,
		network,
	}) => {
		// given
		network.use(
			mockCurrentUserEndpoint({
				successResponse: new HttpResponse(null, {status: 401}),
			}),
		);

		// when
		await page.goto('/operate/decisions?evaluated=true');

		// then
		await expect(page).toHaveURL(/\/operate\/login\?/);
		const url = new URL(page.url());
		expect(url.pathname).toBe('/operate/login');
		const redirect = new URL(url.searchParams.get('redirect') ?? '', 'http://localhost');
		expect(redirect.pathname).toBe('/operate/decisions');
		expect(redirect.searchParams.get('evaluated')).toBe('true');
	});

	test('should keep a sidebar page on reload', async ({page}) => {
		// given
		await page.goto('/operate/processes?active=true&suspended=true&incidents=true');

		// when
		await page.reload();

		// then
		await expect(page).toHaveTitle('Operate: Process Instances');
		await expect(page.locator(CARBON_CLASS_SELECTOR).first()).toBeAttached();
		expect(new URL(page.url()).pathname).toBe('/operate/processes');
	});

	test('should open a sidebar link in a new tab on the public path', async ({page, context}) => {
		// given
		await page.goto('/operate/decisions');
		const href = await page.locator('a[href^="/operate/processes"]').first().getAttribute('href');

		// when
		const newTab = await context.newPage();
		await newTab.goto(href ?? '/operate/processes');

		// then
		await expect(newTab).toHaveTitle('Operate: Process Instances');
		await expect(newTab.locator(CARBON_CLASS_SELECTOR).first()).toBeAttached();
		expect(new URL(newTab.url()).pathname).toBe('/operate/processes');
		await newTab.close();
	});

	test('should apply the theme chosen in the user menu and keep it on reload', async ({page}) => {
		// given
		await page.goto('/operate/decisions');
		await page.getByRole('button', {name: /User menu/}).click();

		// when
		await page.getByRole('radio', {name: 'Dark'}).click();

		// then
		await expect.poll(() => page.evaluate(() => document.documentElement.dataset['carbonTheme'])).toBe('g100');

		// when
		await page.reload();

		// then
		await expect.poll(() => page.evaluate(() => document.documentElement.dataset['carbonTheme'])).toBe('g100');
	});
});

test.describe('Operate Design System flag', () => {
	test.use({enableOperateDesignSystem: true});

	test('should serve Design System at the same URL when the flag is on', async ({page}) => {
		// given
		// when
		await page.goto('/operate/decisions?enableOperateDesignSystem=true');

		// then
		await expect(page.locator('[data-slot]').first()).toBeAttached();
		await expect(page.locator(CARBON_CLASS_SELECTOR)).toHaveCount(0);
		expect(new URL(page.url()).pathname).toBe('/operate/decisions');
	});
});
