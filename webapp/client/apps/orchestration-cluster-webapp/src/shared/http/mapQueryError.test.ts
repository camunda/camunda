/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {ForbiddenError, NotFoundError} from '#/shared/errors';
import {getErrorMessage} from './getErrorMessage';
import {parseRequestError} from './parseRequestError';
import type {RequestError} from './request';
import {mapQueryError} from './mapQueryError';

describe('mapQueryError', () => {
	it('should return ForbiddenError for failed responses with status 403', () => {
		const error: RequestError = {
			variant: 'failed-response',
			response: new Response(null, {status: 403}),
			networkError: null,
		};

		const mapped = mapQueryError(error);
		expect(mapped).toBeInstanceOf(ForbiddenError);
		expect(parseRequestError(mapped)).toMatchObject({kind: 'forbidden', isClientError: true});
	});

	it('should identify a missing resource without losing the server explanation or consuming the response', async () => {
		const problem = createProblemDetails({status: 404, detail: 'The process no longer exists'});
		const response = Response.json(problem, {status: 404});
		const error = mapQueryError({variant: 'failed-response', response, networkError: null});

		expect(error).toBeInstanceOf(NotFoundError);
		expect(parseRequestError(error)).toMatchObject({kind: 'notFound', isClientError: true});
		expect(await getErrorMessage(error)).toBe(problem.detail);
		expect(await response.json()).toEqual(problem);
	});

	it.for([
		{status: 400, kind: 'badRequest', isClientError: true},
		{status: 401, kind: 'unauthorized', isClientError: true},
		{status: 409, kind: 'conflict', isClientError: true},
		{status: 422, kind: 'other', isClientError: true},
		{status: 500, kind: 'serverError', isClientError: false},
		{status: 503, kind: 'serverError', isClientError: false},
	])('should identify a $status without replacing the request error', ({status, kind, isClientError}) => {
		const error: RequestError = {
			variant: 'failed-response',
			response: new Response(null, {status}),
			networkError: null,
		};

		expect(mapQueryError(error)).toBe(error);
		expect(parseRequestError(error)).toMatchObject({kind, isClientError});
	});

	it('should fall back to the status text for non-JSON and already read error bodies', async () => {
		const response = new Response('Missing', {status: 404, statusText: 'Instance not found'});
		const error = mapQueryError({variant: 'failed-response', response, networkError: null});

		expect(await getErrorMessage(error)).toBe('Instance not found');
		expect(await response.text()).toBe('Missing');
		expect(await getErrorMessage(error)).toBe('Instance not found');
	});

	it('should preserve network errors and their message', async () => {
		const error: RequestError = {
			variant: 'network-error',
			response: null,
			networkError: new Error('Failed to fetch'),
		};

		expect(mapQueryError(error)).toBe(error);
		expect(parseRequestError(error)?.kind).toBe('network');
		expect(await getErrorMessage(error)).toBe('Failed to fetch');
	});

	it('should recognize a request aborted with a non-Error reason without displaying it', async () => {
		const error: RequestError = {variant: 'network-error', response: null, networkError: 'superseded'};

		expect(parseRequestError(error)?.kind).toBe('network');
		expect(await getErrorMessage(error)).toBeUndefined();
	});

	it('should not classify unrelated exceptions as request failures', async () => {
		const error = new Error('Invalid data');

		expect(parseRequestError(error)).toBeUndefined();
		expect(await getErrorMessage(error)).toBe(error.message);
	});
});
