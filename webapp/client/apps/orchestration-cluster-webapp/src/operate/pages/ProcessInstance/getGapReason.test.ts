/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import type {TFunction} from 'i18next';
import {it} from '#/vitest-modules/test-extend';
import {getGapReason} from './getGapReason';

const sourceLabels = {
	user: 'users',
	client: 'clients',
	engine: 'the engine',
	unknown: 'unknown actors',
} as const;

const t = (key: string, values?: Record<string, string>) => {
	if (key === 'operate.processInstance.variableHistory.gapReasonNoSourceNamed') {
		return 'Recording started after this variable was created, or this cluster does not record the source of those changes.';
	}

	if (key === 'operate.processInstance.variableHistory.unrecordedSources') {
		return `Changes by ${values?.sources} are not recorded on this cluster.`;
	}

	if (key.startsWith('operate.processInstance.variableHistory.sources.')) {
		const source = key.split('.').at(-1) as keyof typeof sourceLabels;
		return sourceLabels[source];
	}

	return key;
};
const translate = t as unknown as TFunction;

describe('getGapReason', () => {
	it('should return the generic reason when no source is explicitly disabled', () => {
		expect(getGapReason(translate, 'en', {user: true, client: true, engine: true, unknown: true})).toBe(
			'Recording started after this variable was created, or this cluster does not record the source of those changes.',
		);
	});

	it('should use the resolved language for list conjunction when available', () => {
		expect(getGapReason(translate, 'it-IT', {user: false, client: true, engine: false, unknown: true}, 'en')).toBe(
			'Changes by users and the engine are not recorded on this cluster.',
		);
	});
});
