/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {beautifyJSONPreservingNumbers} from './beautifyJSONPreservingNumbers';

describe('beautifyJSONPreservingNumbers', () => {
	it('should keep the raw JSON when beautifying would change numeric lexemes', () => {
		const value = '{"previous":9007199254740992,"next":9007199254740993}';

		expect(beautifyJSONPreservingNumbers(value)).toBe(value);
	});

	it('should keep ordinary JSON formatted and readable', () => {
		const value = '{"invoice":{"id":"A-12","status":"APPROVED"},"amount":42.5}';

		expect(beautifyJSONPreservingNumbers(value)).toBe(
			'{\n\t"invoice": {\n\t\t"id": "A-12",\n\t\t"status": "APPROVED"\n\t},\n\t"amount": 42.5\n}',
		);
	});

	it('should return the raw input for invalid JSON', () => {
		const value = '{"amount":9007199254740993';

		expect(beautifyJSONPreservingNumbers(value)).toBe(value);
	});

	it('should keep the raw JSON when beautifying would change negative zero', () => {
		const value = '{"amount":-0}';

		expect(beautifyJSONPreservingNumbers(value)).toBe(value);
	});
});
