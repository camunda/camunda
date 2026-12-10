/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, it} from 'vitest';
import {createMemoryHistory, createRootRoute, createRoute, createRouter} from '@tanstack/react-router';
import {operateCarbonRewrite, toPublicOperatePath} from './operateCarbonRewrite';

const ORIGIN = 'http://localhost:3000';

const rewriteInput = (isDesignSystemEnabled: boolean, path: string) => {
	const input = operateCarbonRewrite(isDesignSystemEnabled).input;
	return new URL(input?.({url: new URL(path, ORIGIN)}) ?? path, ORIGIN);
};

const rewriteOutput = (isDesignSystemEnabled: boolean, path: string) => {
	const output = operateCarbonRewrite(isDesignSystemEnabled).output;
	return new URL(output?.({url: new URL(path, ORIGIN)}) ?? path, ORIGIN);
};

describe('operateCarbonRewrite', () => {
	it('should map a public Operate path to the Carbon route when the flag is off', () => {
		// given / when
		const internal = rewriteInput(false, '/operate/processes?active=true');

		// then
		expect(internal.pathname).toBe('/operate-carbon/processes');
		expect(internal.search).toBe('?active=true');
	});

	it.for(['/operate/login', '/operate/login/'])('should keep the login path %s public when the flag is off', (path) => {
		// given / when
		const internal = rewriteInput(false, path);

		// then
		expect(internal.pathname).toBe(path);
	});

	it('should map the Carbon route back to the public path on output', () => {
		// given / when
		const publicUrl = rewriteOutput(false, '/operate-carbon/decisions');

		// then
		expect(publicUrl.pathname).toBe('/operate/decisions');
	});

	it('should not mutate the internal URL when mapping it to the public path', () => {
		// given
		const url = new URL('/operate-carbon/processes', ORIGIN);

		// when
		operateCarbonRewrite(false).output?.({url});

		// then
		expect(url.pathname).toBe('/operate-carbon/processes');
	});

	it('should leave the design-system public path untouched when the flag is on', () => {
		// given / when
		const internal = rewriteInput(true, '/operate/processes');

		// then
		expect(internal.pathname).toBe('/operate/processes');
	});

	it('should map an internal Carbon path to the public path when the flag is on', () => {
		// given / when
		const internal = rewriteInput(true, '/operate-carbon/processes');

		// then
		expect(internal.pathname).toBe('/operate/processes');
	});

	it('should resolve the public Carbon path from the internal path', () => {
		// given / when / then
		expect(toPublicOperatePath('/operate-carbon')).toBe('/operate');
		expect(toPublicOperatePath('/operate-carbon?tenantId=tenant-a')).toBe('/operate?tenantId=tenant-a');
		expect(toPublicOperatePath('/operate-carbon#main-content')).toBe('/operate#main-content');
		expect(toPublicOperatePath('/operate-carbonara')).toBe('/operate-carbonara');
		expect(toPublicOperatePath('/operate-carbon/processes/1')).toBe('/operate/processes/1');
		expect(toPublicOperatePath('/tasklist')).toBe('/tasklist');
	});
});

describe('operateCarbonRewrite with a deployment basepath', () => {
	it('should match the Carbon route for a basepath-prefixed public URL', async () => {
		// given
		const rootRoute = createRootRoute();
		const processesRoute = createRoute({getParentRoute: () => rootRoute, path: '/operate-carbon/processes'});
		const router = createRouter({
			routeTree: rootRoute.addChildren([processesRoute]),
			history: createMemoryHistory({initialEntries: ['/camunda/operate/processes?active=true']}),
			basepath: '/camunda',
			rewrite: operateCarbonRewrite(false),
		});

		// when
		await router.load();

		// then
		expect(router.state.location.pathname).toBe('/operate-carbon/processes');
		expect(router.state.matches.map((match) => match.routeId)).toContain('/operate-carbon/processes');
	});

	it('should build the public basepath URL for a Carbon route', () => {
		// given
		const rootRoute = createRootRoute();
		const processesRoute = createRoute({getParentRoute: () => rootRoute, path: '/operate-carbon/processes'});
		const router = createRouter({
			routeTree: rootRoute.addChildren([processesRoute]),
			history: createMemoryHistory({initialEntries: ['/camunda']}),
			basepath: '/camunda',
			rewrite: operateCarbonRewrite(false),
		});

		// when
		const location = router.buildLocation({to: '/operate-carbon/processes'});

		// then
		expect(location.publicHref).toBe('/camunda/operate/processes');
	});
});
