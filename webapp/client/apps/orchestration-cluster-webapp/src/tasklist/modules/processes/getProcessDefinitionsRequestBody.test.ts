/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {getProcessDefinitionsRequestBody} from './getProcessDefinitionsRequestBody';

describe('getProcessDefinitionsRequestBody', () => {
	it('should only request the latest active version of each process', () => {
		expect(getProcessDefinitionsRequestBody({}, []).filter).toEqual(
			expect.objectContaining({isLatestVersion: true, state: 'ACTIVE'}),
		);
	});
});
