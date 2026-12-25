/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import isEqual from 'lodash/isEqual';

class VariableNumberError extends RangeError {
	readonly reason: 'browser' | 'decimal';

	constructor(reason: VariableNumberError['reason']) {
		super(
			reason === 'browser' ? 'This browser cannot preserve the original JSON number' : 'The API would round a decimal',
		);
		this.reason = reason;
	}
}

function compactJSON(value: string, variableName?: string): string {
	const compact = value.replace(/"(?:\\.|[^"\\])*"|[ \t\r\n]+/g, (token) => (token.startsWith('"') ? token : ''));
	return variableName === undefined ? compact : `{${JSON.stringify(variableName)}:${compact}}`;
}

function normalizeDecimal(token: string) {
	const [coefficient = '', exponent = '0'] = token.split(/[eE]/);
	const [integer = '', fraction = ''] = coefficient.split('.');
	const digits = integer + fraction;
	let end = digits.length;
	while (digits[end - 1] === '0') {
		end--;
	}
	const significant = digits.slice(0, end);
	return significant === '' || significant === '-'
		? {coefficient: 0n, exponent: 0n}
		: {coefficient: BigInt(significant), exponent: BigInt(exponent) + BigInt(integer.length - end)};
}

function isSameDecimal(token: string, serialized: string) {
	return token === serialized || isEqual(normalizeDecimal(token), normalizeDecimal(serialized));
}

function validateDecimalForSave(token: string, number: number) {
	if (!/[.eE]/.test(token)) {
		return;
	}
	const shortest = number.toExponential();
	const javaDouble = shortest.includes('.') ? shortest : number.toExponential(1);
	if (!Number.isFinite(number) || !isSameDecimal(token, javaDouble)) {
		throw new VariableNumberError('decimal');
	}
}

function parseVariableJSON(value: string, mode: 'preserve' | 'compare' | 'save' = 'preserve'): unknown {
	if (!('rawJSON' in JSON) || typeof JSON.rawJSON !== 'function') {
		const parsed: unknown = JSON.parse(value);
		for (const [, token] of value.matchAll(/"(?:\\.|[^"\\])*"|(-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)/g)) {
			if (token === undefined) {
				continue;
			}
			const number = Number(token);
			if (mode === 'save') {
				validateDecimalForSave(token, number);
			}
			if (!Number.isFinite(number) || Object.is(number, -0) || !isSameDecimal(token, String(number))) {
				throw new VariableNumberError('browser');
			}
		}
		return parsed;
	}

	const {rawJSON} = JSON;
	return JSON.parse(value, (_key, item: unknown, context?: {source?: string}) => {
		if (typeof item !== 'number') {
			return item;
		}
		const source = context?.source;
		if (source === undefined) {
			throw new VariableNumberError('browser');
		}
		if (mode === 'compare') {
			return normalizeDecimal(source);
		}
		if (mode === 'save') {
			validateDecimalForSave(source, item);
		}
		return source === JSON.stringify(item) ? item : rawJSON(source);
	});
}

function isSameVariableJSON(a: string, b: string) {
	if (a === b) {
		return true;
	}
	try {
		return isEqual(parseVariableJSON(a, 'compare'), parseVariableJSON(b, 'compare'));
	} catch (error) {
		if (error instanceof SyntaxError || error instanceof RangeError) {
			return false;
		}
		throw error;
	}
}

function beautifyEditorJSON(value: string): string {
	try {
		return JSON.stringify(parseVariableJSON(value), null, '\t');
	} catch (error) {
		if (error instanceof SyntaxError || error instanceof RangeError) {
			return value;
		}
		throw error;
	}
}

export {beautifyEditorJSON, compactJSON, isSameVariableJSON, parseVariableJSON, VariableNumberError};
