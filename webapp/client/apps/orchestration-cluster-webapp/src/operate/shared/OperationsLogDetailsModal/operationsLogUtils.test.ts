/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import i18n from 'i18next';
import {afterEach, describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {createAuditLog} from '#/shared-test-modules/api-mocks/audit-logs';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {getVariableHistoryLink} from './operationsLogUtils';

const defaultConfig = createSystemConfiguration();
const multiTenantConfig = createSystemConfiguration({
	deployment: {
		...defaultConfig.deployment,
		isMultiTenancyEnabled: true,
	},
});

describe('getVariableHistoryLink', () => {
	const t = i18n.t.bind(i18n);

	afterEach(() => {
		clearSessionState('clientConfig');
	});

	it('should return null when variable history is disabled', () => {
		expect(
			getVariableHistoryLink(
				t,
				createAuditLog({entityType: 'VARIABLE', processInstanceKey: '2251799813685250'}),
				false,
			),
		).toBeNull();
	});

	it.for([
		{name: 'non-variable entity', entityType: 'USER_TASK', processInstanceKey: '2251799813685250'},
		{name: 'missing process instance key', entityType: 'VARIABLE', processInstanceKey: null},
		{name: 'invalid process instance key', entityType: 'VARIABLE', processInstanceKey: '-1'},
	] as const)('should return null for $name', ({entityType, processInstanceKey}) => {
		expect(getVariableHistoryLink(t, createAuditLog({entityType, processInstanceKey}), true)).toBeNull();
	});

	it('should preserve tenant and element scope while omitting root process scope', () => {
		storeSessionState('clientConfig', multiTenantConfig);
		const item = createAuditLog({
			entityType: 'VARIABLE',
			entityDescription: ' order total ',
			entityKey: '9001',
			processInstanceKey: '2251799813685250',
			elementInstanceKey: '2251799813685392',
			tenantId: 'retail',
		});
		const scopedLink = getVariableHistoryLink(t, item, true);
		const rootScopeLink = getVariableHistoryLink(
			t,
			{
				...item,
				elementInstanceKey: item.processInstanceKey,
			},
			true,
		);

		expect(scopedLink).toEqual({
			params: {processInstanceId: '2251799813685250'},
			search: {
				variableHistory: '9001',
				tenantId: 'retail',
				elementInstanceKey: '2251799813685392',
			},
			'aria-label': 'View history of order total',
		});
		expect(rootScopeLink?.search).toEqual({variableHistory: '9001', tenantId: 'retail'});
	});

	it.for([
		{
			name: 'specific tenant is not selected',
			config: multiTenantConfig,
			tenantId: 'all',
		},
		{
			name: 'multi-tenancy is disabled',
			config: defaultConfig,
			tenantId: 'retail',
		},
	] as const)('should omit tenant filter when $name', ({config, tenantId}) => {
		storeSessionState('clientConfig', config);

		expect(
			getVariableHistoryLink(
				t,
				createAuditLog({
					entityType: 'VARIABLE',
					entityDescription: null,
					entityKey: '9001',
					processInstanceKey: '2251799813685250',
					tenantId,
				}),
				true,
			),
		).toEqual({
			params: {processInstanceId: '2251799813685250'},
			search: expect.objectContaining({tenantId: undefined}),
			'aria-label': 'View history of 9001',
		});
	});
});
