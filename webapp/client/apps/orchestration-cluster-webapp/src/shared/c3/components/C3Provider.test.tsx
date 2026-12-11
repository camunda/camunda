/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {render} from 'vitest-browser-react';
import {afterEach, describe, expect, vi} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {themeStore} from '#/shared/theme/theme';
import {ThemeProvider} from '#/shared/theme/ThemeProvider';
import {C3Provider} from './C3Provider';

vi.mock('#/shared/config/getBootConfig', () => ({
	getBootConfig: () => ({organizationId: 'organization-id', clusterId: 'cluster-id'}),
}));

const toBase64Url = (value: object) =>
	btoa(JSON.stringify(value)).replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_');

const tokenWithThemeClaim = (theme: 'light' | 'dark') =>
	`${toBase64Url({alg: 'none'})}.${toBase64Url({'https://camunda.com/settings': {theme}})}.signature`;

describe('C3Provider', () => {
	afterEach(() => {
		themeStore.reset();
		localStorage.clear();
	});

	it('should apply the stored theme choice to Carbon when the token claim is stale', async () => {
		themeStore.changeTheme('light');

		await render(
			<ThemeProvider>
				<C3Provider currentApp="operate" initialSaasToken={tokenWithThemeClaim('dark')}>
					<div />
				</C3Provider>
			</ThemeProvider>,
		);

		await expect.poll(() => document.documentElement.dataset['carbonTheme']).toBe('g10');
	});
});
