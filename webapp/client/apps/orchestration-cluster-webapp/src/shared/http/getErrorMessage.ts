/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {parseRequestError, readProblemDetail} from './parseRequestError';

async function getErrorMessage(error: unknown): Promise<string | undefined> {
	const parsed = parseRequestError(error);
	if (parsed?.kind === 'network') {
		return parsed.networkError instanceof Error ? parsed.networkError.message : undefined;
	}

	if (!parsed?.response) {
		return error instanceof Error ? error.message : undefined;
	}

	const {response} = parsed;
	const problem = await readProblemDetail(response);

	return [problem?.detail, response.statusText].find((message) => message?.trim());
}

export {getErrorMessage};
