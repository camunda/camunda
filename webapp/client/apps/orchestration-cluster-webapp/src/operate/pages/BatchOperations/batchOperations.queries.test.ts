/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {batchOperationSortFieldEnum} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {batchOperationsSearchSchema} from './batchOperations.queries';

const MALFORMED_SORT_CASES = [
	{sort: 'bogus+DESC'},
	{sort: 'endDate+SIDEWAYS'},
	{sort: 'endDate'},
	{sort: ''},
	{sort: 42},
	{sort: true},
	{sort: ['startDate+ASC']},
	{sort: {field: 'startDate'}},
] as const;

const FIELD_AND_ORDER_CASES = batchOperationSortFieldEnum.options.flatMap((field) =>
	(['ASC', 'DESC'] as const).map((order) => [field, order] as const),
);

describe('batchOperationsSearchSchema', () => {
	it.for(MALFORMED_SORT_CASES)('should fall back to the default sort for the malformed sort $sort', ({sort}) => {
		expect(batchOperationsSearchSchema.parse({sort}).sort).toBe('endDate+DESC');
	});

	it.for(FIELD_AND_ORDER_CASES)('should accept %s with order %s', ([field, order]) => {
		expect(batchOperationsSearchSchema.parse({sort: `${field}+${order}`}).sort).toBe(`${field}+${order}`);
	});

	it.for(batchOperationSortFieldEnum.options)('should accept a lowercase order for %s', (field) => {
		expect(batchOperationsSearchSchema.parse({sort: `${field}+asc`}).sort).toBe(`${field}+ASC`);
	});
});
