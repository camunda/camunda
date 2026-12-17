/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {it} from '#/vitest-modules/test-extend';
import {afterEach, beforeEach, describe, expect} from 'vitest';

async function reloadPage() {
	return import(/* @vite-ignore */ `./feature-flags.ts?load=${crypto.randomUUID()}`) as Promise<
		typeof import('./feature-flags')
	>;
}

async function loadPage(search = '') {
	window.history.replaceState(window.history.state, '', `${window.location.pathname}${search}`);

	return reloadPage();
}

describe('runtime feature flags', () => {
	const initialUrl = window.location.href;

	beforeEach(() => {
		sessionStorage.clear();
	});

	afterEach(() => {
		window.history.replaceState(window.history.state, '', initialUrl);
		sessionStorage.clear();
	});

	it('should disable a flag by default', async () => {
		const {isRuntimeFeatureEnabled} = await loadPage();

		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(false);
	});

	it('should enable a flag from the URL', async () => {
		const {isRuntimeFeatureEnabled} = await loadPage('?enableExampleFeature=true');

		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(true);
	});

	it('should keep a flag enabled from the URL after navigating to a URL without it', async () => {
		const {isRuntimeFeatureEnabled: isEnabledOnFirstLoad} = await loadPage('?enableExampleFeature=true');
		isEnabledOnFirstLoad('exampleFeature');

		const {isRuntimeFeatureEnabled} = await loadPage('?page=2');

		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(true);
	});

	it('should keep a flag enabled when another stored flag has been retired', async () => {
		sessionStorage.setItem('enabledFeatureFlags', JSON.stringify(['retiredFeature', 'exampleFeature']));

		const {isRuntimeFeatureEnabled} = await loadPage();

		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(true);
	});

	it('should disable a previously enabled flag from the URL', async () => {
		const {isRuntimeFeatureEnabled: isEnabledOnFirstLoad} = await loadPage('?enableExampleFeature=true');
		isEnabledOnFirstLoad('exampleFeature');

		const {isRuntimeFeatureEnabled: isEnabledOnSecondLoad} = await loadPage('?enableExampleFeature=false');
		const isEnabledAfterDisabling = isEnabledOnSecondLoad('exampleFeature');
		const {isRuntimeFeatureEnabled} = await loadPage();

		expect(isEnabledAfterDisabling).toBe(false);
		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(false);
	});

	it.for(['', '?enableExampleFeature=yes'])(
		'should keep a stored flag enabled when the URL is "%s"',
		async (search) => {
			const {isRuntimeFeatureEnabled: isEnabledOnFirstLoad} = await loadPage('?enableExampleFeature=true');
			isEnabledOnFirstLoad('exampleFeature');

			const {isRuntimeFeatureEnabled} = await loadPage(search);

			expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(true);
		},
	);

	it('should enable a disabled flag after toggling it and reloading', async () => {
		const {toggleRuntimeFeature} = await loadPage();

		toggleRuntimeFeature('exampleFeature');
		const {isRuntimeFeatureEnabled} = await reloadPage();

		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(true);
	});

	it('should disable a flag enabled from the URL after toggling it and reloading', async () => {
		const {isRuntimeFeatureEnabled: isEnabledOnFirstLoad, toggleRuntimeFeature} = await loadPage(
			'?enableExampleFeature=true&page=2',
		);
		isEnabledOnFirstLoad('exampleFeature');

		toggleRuntimeFeature('exampleFeature');
		const {isRuntimeFeatureEnabled} = await reloadPage();

		expect(isRuntimeFeatureEnabled('exampleFeature')).toBe(false);
		expect(window.location.search).toBe('?page=2');
	});
});
