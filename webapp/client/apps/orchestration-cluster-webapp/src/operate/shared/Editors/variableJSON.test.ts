/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {beautifyEditorJSON, compactJSON, isSameVariableJSON, parseVariableJSON} from './variableJSON';

it('should preserve numeric tokens and quoted whitespace when formatting and copying a variable', () => {
	const json = String.raw`{"values":[-0,0.1234567890123456789,1.20e+5],"label":"a \"quoted\"  value"}`;

	const formatted = beautifyEditorJSON(json);

	expect(compactJSON(formatted, 'a"b')).toBe(`{"a\\"b":${json}}`);
	expect(JSON.stringify(parseVariableJSON(formatted))).toBe(json);
});

it.for(['9007199254740997.0', '9.007199254740997e15', '-0.1234567890123456789', '5e-324', '1e-400', '1e400'])(
	'should allow viewing but not saving a nested decimal that would lose precision: %s',
	(number) => {
		const json = `{"amounts":[${number}]}`;

		expect(compactJSON(beautifyEditorJSON(json))).toBe(json);
		expect(() => parseVariableJSON(json, 'save')).toThrow(RangeError);
	},
);

it('should preserve integers, round-trippable decimals and numeric strings when saving', () => {
	const json = '{"values":[9007199254740997,0.10,-1.20e+3,-0.0,4.9e-324,"9007199254740997.0"]}';

	expect(JSON.stringify(parseVariableJSON(json, 'save'))).toBe(json);
});

it.for([
	['9007199254740995', '9007199254740997'],
	['9007199254740992.0', '9007199254740993.0'],
	['9.007199254740992e15', '9.007199254740993e15'],
	['0.12345678901234567890', '0.12345678901234567891'],
	['1e-400', '0'],
	['"1"', '1'],
] as const)('should distinguish a stale %s from the submitted %s', ([stale, submitted]) => {
	expect(isSameVariableJSON(`{"amount":${stale}}`, `{"amount":${submitted}}`)).toBe(false);
});

it('should recognize a saved value when only the key order and number notation changed', () => {
	expect(
		isSameVariableJSON(
			'{"amount":9007199254740993,"other":[-0.012300,1e-4]}',
			'{"other":[-123e-4,0.00010],"amount":9.007199254740993e+15}',
		),
	).toBe(true);
});

describe('without raw JSON support', () => {
	beforeEach(() => {
		vi.stubGlobal('JSON', {parse: JSON.parse, stringify: JSON.stringify});
	});

	afterEach(() => {
		vi.unstubAllGlobals();
	});

	it('should allow equivalent decimal and exponent spellings and ignore numbers in strings', () => {
		const json = String.raw`{"amounts":[1.0,1e3,-1.2300e-2],"label":"id: \"9007199254740993\""}`;

		expect(parseVariableJSON(json)).toEqual({amounts: [1, 1000, -0.0123], label: 'id: "9007199254740993"'});
	});

	it('should refuse a decimal the browser can preserve but the API would change', () => {
		expect(() => parseVariableJSON('5e-324', 'save')).toThrow(RangeError);
	});

	it.for(['9007199254740993', '0.1234567890123456789', '1e400', '-0'])(
		'should show the original value and refuse to save a lossy conversion of %s',
		(number) => {
			const json = `{"amount":${number}}`;

			expect(beautifyEditorJSON(json)).toBe(json);
			expect(() => parseVariableJSON(json)).toThrow(RangeError);
		},
	);
});
