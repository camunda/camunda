/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, it} from 'vitest';
import {ForbiddenError} from '#/shared/errors';
import type {RequestError} from './request';
import {queries} from './queries';

function failedResponseError(status: number): RequestError {
	return {
		variant: 'failed-response',
		response: new Response(null, {status}),
		networkError: null,
	};
}

describe('user task variable queries retry policy', () => {
	it.each([
		['queryAllVariablesByUserTask', () => queries.queryAllVariablesByUserTask('2251799813685760')],
		['queryVariablesByUserTask', () => queries.queryVariablesByUserTask('2251799813685760', {})],
	])('%s retries transient 404 responses up to 5 times and does not retry other errors', (_, createOptions) => {
		const options = createOptions();
		const {retry, retryDelay} = options;

		expect(retryDelay).toBe(500);
		if (typeof retry !== 'function') {
			throw new Error('Expected retry to be a function');
		}

		const notFoundError = failedResponseError(404);
		expect(retry(0, notFoundError)).toBe(true);
		expect(retry(4, notFoundError)).toBe(true);
		expect(retry(5, notFoundError)).toBe(false);

		expect(retry(0, failedResponseError(500))).toBe(false);
		expect(retry(0, new ForbiddenError())).toBe(false);
		expect(
			retry(0, {
				variant: 'network-error',
				response: null,
				networkError: new Error('Failed to fetch'),
			}),
		).toBe(false);
	});
});
