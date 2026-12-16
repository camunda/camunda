/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {parseRequestError, readProblemDetail} from '#/shared/http/parseRequestError';

async function isDuplicateClusterVariableError(error: unknown): Promise<boolean> {
	const failure = parseRequestError(error);
	if (failure?.kind !== 'conflict') {
		return false;
	}

	const problem = await readProblemDetail(failure.response);
	return problem !== undefined && /already exists/i.test(problem.detail);
}

export {isDuplicateClusterVariableError};
