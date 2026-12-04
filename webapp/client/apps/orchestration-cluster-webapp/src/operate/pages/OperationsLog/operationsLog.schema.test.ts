/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {
	createMemoryHistory,
	createRootRoute,
	createRoute,
	createRouter,
	parseSearchWith,
	stringifySearchWith,
} from '@tanstack/react-router';
import {parseSearchValueSafe} from '#/shared/parseSearchValueSafe';
import {it} from '#/vitest-modules/test-extend';
import {operationsLogSearchSchema, stripLegacyFilters} from './operationsLog.schema';

const TENANT_B = '<tenant-B>';

async function createSearchRouter(initialEntry: string) {
	const root = createRootRoute();
	const route = createRoute({
		getParentRoute: () => root,
		path: '/operate/operations-log',
		validateSearch: operationsLogSearchSchema,
		search: {middlewares: [stripLegacyFilters]},
	});
	const router = createRouter({
		routeTree: root.addChildren([route]),
		history: createMemoryHistory({initialEntries: [initialEntry]}),
		parseSearch: parseSearchWith(parseSearchValueSafe),
		stringifySearch: stringifySearchWith(JSON.stringify, parseSearchValueSafe),
	});
	await router.load();
	return router;
}

describe('operationsLogSearchSchema', () => {
	it.for(['process', 'processDefinitionId'] as const)('should keep a numeric-looking %s as a string', (key) => {
		expect(operationsLogSearchSchema.parse({[key]: 123}).process).toBe('123');
	});
});

describe('stripLegacyFilters', () => {
	it('should drop legacy aliases on navigation and keep filters through Back, Forward and reload', async () => {
		const router = await createSearchRouter(
			'/operate/operations-log?tenantId=%3Ctenant-B%3E&processDefinitionId=invoice&processDefinitionVersion=2&operationType=CREATE,UPDATE',
		);
		expect(router.state.matches.at(-1)?.search).toMatchObject({
			tenantId: TENANT_B,
			process: 'invoice',
			version: 2,
			operationType: ['CREATE', 'UPDATE'],
		});

		await router.navigate({
			to: '/operate/operations-log',
			search: (search) => ({...search, process: 'shipment', version: 5}),
		});
		const updatedHref = router.state.location.href;

		expect(updatedHref).not.toContain('processDefinitionId');
		expect(updatedHref).not.toContain('processDefinitionVersion');
		expect(router.state.matches.at(-1)?.search).toMatchObject({
			tenantId: TENANT_B,
			process: 'shipment',
			version: 5,
			operationType: ['CREATE', 'UPDATE'],
		});

		router.history.back();
		await router.load();
		expect(router.state.matches.at(-1)?.search).toMatchObject({process: 'invoice', version: 2});

		router.history.forward();
		await router.load();
		expect(router.state.location.href).toBe(updatedHref);

		const reloaded = await createSearchRouter(updatedHref);
		expect(reloaded.state.matches.at(-1)?.search).toMatchObject({
			tenantId: TENANT_B,
			process: 'shipment',
			version: 5,
			operationType: ['CREATE', 'UPDATE'],
		});
	});

	it('should turn a legacy All versions choice into allVersions that survives reload', async () => {
		const router = await createSearchRouter(
			'/operate/operations-log?tenantId=%3Ctenant-A%3E&processDefinitionId=invoice&processDefinitionVersion=all',
		);

		await router.navigate({to: '/operate/operations-log', search: (search) => ({...search, actorId: 'operator'})});

		expect(router.state.location.href).not.toContain('processDefinitionVersion');
		const reloaded = await createSearchRouter(router.state.location.href);
		expect(reloaded.state.matches.at(-1)?.search).toMatchObject({
			process: 'invoice',
			allVersions: true,
			actorId: 'operator',
		});
	});
});
