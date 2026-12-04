/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import i18n from 'i18next';
import {z} from 'zod';
import type {QueryProcessInstancesRequestBody} from '@camunda/camunda-api-zod-schemas/8.11';

const VARIABLE_OPERATORS = ['equals', 'notEqual', 'contains', 'oneOf', 'exists', 'doesNotExist'] as const;
type VariableOperator = (typeof VARIABLE_OPERATORS)[number];
type VariableCondition = {name: string; operator: VariableOperator; value: string};
type VariableEntry = NonNullable<NonNullable<QueryProcessInstancesRequestBody['filter']>['variables']>[number];
type ConditionErrors = {name?: string; value?: string};

const STRUCTURAL_CHARS_RE = /[{}[\]"]/;
const INTEGER_RE = /^-?(?:0|[1-9]\d*)$/;
// Strings are matched first, so digits inside of them are consumed and never marked.
const JSON_STRING_OR_NUMBER_RE = /"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g;
const UNSAFE_INTEGER_MARKER = '\0unsafe-integer:';
const ENCODED_UNSAFE_INTEGER_RE = /"\\u0000unsafe-integer:(-?\d+)"/g;

function isValueRequired(operator: VariableOperator) {
	return operator !== 'exists' && operator !== 'doesNotExist';
}

function getInlineCondition(conditions: VariableCondition[]): VariableCondition | undefined {
	const [condition] = conditions;
	return conditions.length === 1 && condition?.operator === 'equals' ? condition : undefined;
}

function markUnsafeIntegers(input: string) {
	return input.replace(JSON_STRING_OR_NUMBER_RE, (token) =>
		INTEGER_RE.test(token) && !Number.isSafeInteger(Number(token))
			? JSON.stringify(`${UNSAFE_INTEGER_MARKER}${token}`)
			: token,
	);
}

/**
 * Parses like `JSON.parse`, but reads integers a double cannot represent as `BigInt`. Variables hold any 64-bit
 * integer and are matched by their exact JSON text, and the reviver alone would only see the already rounded number.
 */
function parseVariableJson(input: string): unknown {
	return JSON.parse(markUnsafeIntegers(input), (key, value: unknown) => {
		if (key.startsWith(UNSAFE_INTEGER_MARKER)) {
			throw new SyntaxError('Unexpected number as JSON object key');
		}
		return typeof value === 'string' && value.startsWith(UNSAFE_INTEGER_MARKER)
			? BigInt(value.slice(UNSAFE_INTEGER_MARKER.length))
			: value;
	});
}

function stringifyVariableJson(value: unknown, space?: number) {
	return JSON.stringify(
		value,
		(_key, member: unknown) => (typeof member === 'bigint' ? `${UNSAFE_INTEGER_MARKER}${member.toString()}` : member),
		space,
	).replace(ENCODED_UNSAFE_INTEGER_RE, '$1');
}

function parseScalar(input: string): unknown {
	try {
		return parseVariableJson(input);
	} catch {
		return input;
	}
}

function smartTransformValue(raw: string, operator: VariableOperator): unknown {
	const isList = operator === 'oneOf';
	const trimmed = (isList ? raw.trim().replace(/^,+|,+$/g, '') : raw).trim();
	if (trimmed === '') {
		return '';
	}
	try {
		return parseVariableJson(trimmed);
	} catch {
		if (isList && trimmed.includes(',') && !STRUCTURAL_CHARS_RE.test(trimmed)) {
			return trimmed
				.split(',')
				.map((part) => part.trim())
				.filter((part) => part !== '')
				.map(parseScalar);
		}
		if (!STRUCTURAL_CHARS_RE.test(trimmed)) {
			return trimmed;
		}
		throw new Error(i18n.t('operate.processes.variableFilter.valueInvalid', {value: raw}));
	}
}

function validateCondition({name, operator, value}: VariableCondition): ConditionErrors {
	const errors: ConditionErrors = {};
	if (!name.trim()) {
		errors.name = i18n.t('operate.processes.variableFilter.nameRequired');
	}
	if (isValueRequired(operator)) {
		if (!value.trim()) {
			errors.value = i18n.t('operate.processes.variableFilter.valueRequired');
		} else if (operator !== 'contains') {
			try {
				smartTransformValue(value, operator);
			} catch (error) {
				errors.value = (error as Error).message;
			}
		}
	}
	return errors;
}

function hasErrors(errors: ConditionErrors) {
	return Object.keys(errors).length > 0;
}

const variableConditionSchema = z
	.object({
		name: z.string(),
		operator: z.enum(VARIABLE_OPERATORS),
		value: z.string(),
	})
	.refine((condition) => !hasErrors(validateCondition(condition)));

function toVariableEntry({name, operator, value}: VariableCondition): VariableEntry {
	switch (operator) {
		case 'exists':
		case 'doesNotExist':
			return {name, value: {$exists: operator === 'exists'}};
		case 'contains':
			return {name, value: {$like: `*${value}*`}};
		case 'oneOf': {
			const parsed = smartTransformValue(value, operator);
			return {
				name,
				value: {$in: (Array.isArray(parsed) ? parsed : [parsed]).map((item) => stringifyVariableJson(item))},
			};
		}
		case 'equals':
			return {name, value: {$eq: stringifyVariableJson(smartTransformValue(value, operator))}};
		case 'notEqual':
			return {name, value: {$neq: stringifyVariableJson(smartTransformValue(value, operator))}};
	}
}

export {
	VARIABLE_OPERATORS,
	isValueRequired,
	getInlineCondition,
	parseVariableJson,
	stringifyVariableJson,
	smartTransformValue,
	validateCondition,
	hasErrors,
	variableConditionSchema,
	toVariableEntry,
};
export type {VariableCondition, VariableOperator, ConditionErrors};
