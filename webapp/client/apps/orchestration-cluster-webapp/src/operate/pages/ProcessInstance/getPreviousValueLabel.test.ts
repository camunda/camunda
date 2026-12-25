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
import {getPreviousValueLabel} from './getPreviousValueLabel';

describe('getPreviousValueLabel', () => {
	const t = i18n.t.bind(i18n);

	it.for([
		{kind: 'initial', expected: null},
		{kind: 'value', value: '"paid"', expected: 'Previous recorded value'},
		{kind: 'notRecorded', expected: 'Previous value not recorded'},
	] as const)('should return "$expected" for $kind previous value', ({expected, ...previousValue}) => {
		expect(getPreviousValueLabel(t, previousValue, 'Previous recorded value')).toBe(expected);
	});
});
