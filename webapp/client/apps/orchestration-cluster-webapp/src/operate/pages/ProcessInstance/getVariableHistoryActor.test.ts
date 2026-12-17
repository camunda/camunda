/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import i18n from 'i18next';
import {describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {getVariableHistoryActor} from './getVariableHistoryActor';

const getElementName = (elementId: string) => `Element ${elementId}`;

describe('getVariableHistoryActor', () => {
	const t = i18n.t.bind(i18n);

	it.for([
		{
			actorType: 'USER',
			actorId: 'demo',
			agentElementId: null,
			expected: {typeLabel: 'User', name: 'demo'},
		},
		{
			actorType: 'USER',
			actorId: null,
			agentElementId: null,
			expected: {typeLabel: 'User', name: 'Unknown'},
		},
		{
			actorType: 'CLIENT',
			actorId: 'api-client',
			agentElementId: null,
			expected: {typeLabel: 'Client (job worker or integration)', name: 'api-client'},
		},
		{
			actorType: 'CLIENT',
			actorId: null,
			agentElementId: null,
			expected: {typeLabel: 'Client (job worker or integration)', name: 'Unknown'},
		},
		{
			actorType: 'CLIENT',
			actorId: 'ai-client',
			agentElementId: 'Task_1',
			expected: {typeLabel: 'AI agent · ai-client', name: 'Element Task_1'},
		},
		{
			actorType: 'ENGINE',
			actorId: null,
			agentElementId: null,
			expected: {typeLabel: 'Engine (mapping or script)', name: 'Engine (mapping or script)'},
		},
		{
			actorType: 'UNKNOWN',
			actorId: null,
			agentElementId: null,
			expected: {typeLabel: 'Unknown', name: 'Unknown'},
		},
	] as const)('should resolve actor labels for $actorType ($actorId)', ({expected, ...actor}) => {
		expect(getVariableHistoryActor(actor, {t, getElementName})).toEqual(expected);
	});
});
