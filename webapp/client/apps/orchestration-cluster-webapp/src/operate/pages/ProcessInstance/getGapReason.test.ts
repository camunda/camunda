/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import i18next from 'i18next';
import {beforeAll, describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {getGapReason} from './getGapReason';

const i18n = i18next.createInstance();

describe('getGapReason', () => {
	beforeAll(async () => {
		await i18n.init({
			lng: 'en',
			fallbackLng: 'en',
			resources: {
				en: {
					translation: {
						operate: {
							processInstance: {
								variableHistory: {
									gapReasonNoSourceNamed:
										'Recording started after this variable was created, or this cluster does not record the source of those changes.',
									unrecordedSources: 'Changes by {{sources}} are not recorded on this cluster.',
									sources: {
										user: 'users',
										client: 'clients',
										engine: 'the engine',
										unknown: 'unknown actors',
									},
								},
							},
						},
					},
				},
			},
		});
	});

	it('should return the generic reason when no source is explicitly disabled', () => {
		expect(getGapReason(i18n.t.bind(i18n), 'en', {user: true, client: true, engine: true, unknown: true})).toBe(
			'Recording started after this variable was created, or this cluster does not record the source of those changes.',
		);
	});

	it('should use the resolved language for list conjunction when available', () => {
		expect(
			getGapReason(i18n.t.bind(i18n), 'it-IT', {user: false, client: true, engine: false, unknown: true}, 'en'),
		).toBe('Changes by users and the engine are not recorded on this cluster.');
	});
});
