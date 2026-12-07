/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {operationsLogSearchSchema} from './operationsLog.schema';

describe('operationsLogSearchSchema', () => {
	it.for(['process', 'processDefinitionId'] as const)('should keep a numeric-looking %s as a string', (key) => {
		expect(operationsLogSearchSchema.parse({[key]: 123}).process).toBe('123');
	});

	it.for([
		{search: {version: 'invalid'}},
		{search: {version: true}},
		{search: {processDefinitionVersion: true}},
		{search: {operationType: 'CREATE,INVALID'}},
		{search: {entityType: 'JOB,INVALID'}},
	] as const)('should reject invalid legacy search values', ({search}) => {
		expect(operationsLogSearchSchema.safeParse(search).success).toBe(false);
	});
});
