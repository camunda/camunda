/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {parseRequestError, readProblemDetail} from '#/shared/http/parseRequestError';

// A 409 is also returned when the claim name/value pair already exists (see
// `MAPPING_RULE_SAME_CLAIM_ALREADY_EXISTS_ERROR_MESSAGE` in the engine). Only the `detail` message
// distinguishes the two conflicts, since both share the same status and title.
const DUPLICATE_ID_DETAIL_PATTERN = /with this id already exists/i;

async function isDuplicateMappingRuleIdError(error: unknown): Promise<boolean> {
	const failure = parseRequestError(error);
	if (failure?.kind !== 'conflict') {
		return false;
	}

	const problem = await readProblemDetail(failure.response);
	return problem !== undefined && DUPLICATE_ID_DETAIL_PATTERN.test(problem.detail);
}

export {isDuplicateMappingRuleIdError};
