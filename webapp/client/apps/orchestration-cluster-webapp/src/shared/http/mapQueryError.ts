/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {ForbiddenError, NotFoundError} from '#/shared/errors';
import {parseRequestError} from './parseRequestError';
import type {RequestError} from './request';

function mapQueryError(error: RequestError): RequestError | ForbiddenError | NotFoundError {
	switch (parseRequestError(error)?.kind) {
		case 'forbidden':
			return new ForbiddenError();
		case 'notFound':
			return new NotFoundError(error.response);
		default:
			return error;
	}
}

export {mapQueryError};
