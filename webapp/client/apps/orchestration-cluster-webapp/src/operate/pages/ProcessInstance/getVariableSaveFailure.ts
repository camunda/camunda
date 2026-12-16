/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {getErrorMessage} from '#/shared/http/getErrorMessage';
import {parseRequestError} from '#/shared/http/parseRequestError';
import {VariableSaveError} from './VariableSaveError';

async function getVariableSaveFailure(error: unknown) {
	if (!(error instanceof VariableSaveError)) {
		return {isForbidden: false, message: parseRequestError(error)?.response?.statusText};
	}

	const failure = parseRequestError(error.requestError);
	const isForbidden = failure?.kind === 'forbidden';
	return {
		isForbidden,
		message: failure?.response && !isForbidden ? await getErrorMessage(error.requestError) : undefined,
	};
}

export {getVariableSaveFailure};
