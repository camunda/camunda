/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {problemDetailResponseSchema} from '@camunda/camunda-api-zod-schemas/8.11';
import {ForbiddenError, NotFoundError} from '#/shared/errors';
import {requestErrorSchema} from './request';

function getHttpErrorKind(status: number) {
	switch (status) {
		case 400:
			return 'badRequest';
		case 401:
			return 'unauthorized';
		case 403:
			return 'forbidden';
		case 404:
			return 'notFound';
		case 409:
			return 'conflict';
		default:
			return status >= 500 ? 'serverError' : 'other';
	}
}

function parseRequestError(error: unknown) {
	if (error instanceof ForbiddenError) {
		return {kind: 'forbidden', response: null, isClientError: true} as const;
	}
	if (error instanceof NotFoundError) {
		return {kind: 'notFound', response: error.response, isClientError: true} as const;
	}

	const requestError = requestErrorSchema.safeParse(error).data;
	if (!requestError) {
		return undefined;
	}
	if (requestError.variant === 'network-error') {
		return {kind: 'network', response: null, networkError: requestError.networkError, isClientError: false} as const;
	}

	const {response} = requestError;
	return {
		kind: getHttpErrorKind(response.status),
		response,
		isClientError: response.status >= 400 && response.status < 500,
	} as const;
}

async function readErrorBody(response: Response): Promise<unknown> {
	if (response.body === null || response.bodyUsed || response.body.locked) {
		return undefined;
	}
	return response
		.clone()
		.json()
		.catch(() => undefined);
}

async function readProblemDetail(response: Response) {
	return problemDetailResponseSchema.safeParse(await readErrorBody(response)).data;
}

export {parseRequestError, readErrorBody, readProblemDetail};
