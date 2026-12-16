/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {getErrorMessage} from '#/shared/http/getErrorMessage';
import {requestErrorSchema, type RequestError} from '#/shared/http/request';

class VariableSaveError extends Error {
	private readonly requestError: RequestError;

	constructor(requestError: RequestError) {
		super('Variable update rejected');
		this.requestError = requestError;
	}

	static async details(error: unknown) {
		if (error instanceof VariableSaveError) {
			const {response} = error.requestError;
			return {
				status: response?.status,
				message: response && response.status !== 403 ? await getErrorMessage(error.requestError) : undefined,
			};
		}

		const response = requestErrorSchema.safeParse(error).data?.response ?? null;
		return {status: response?.status, message: response?.statusText};
	}
}

export {VariableSaveError};
