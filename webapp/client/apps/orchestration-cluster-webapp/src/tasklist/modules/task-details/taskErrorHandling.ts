/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {t} from 'i18next';
import {z} from 'zod';
import {parseRequestError, readErrorBody} from '#/shared/http/parseRequestError';
import type {RequestError} from '#/shared/http/request';
import {parseDenialReason, type TaskAction} from './parseDenialReason';

type TaskActionFailure = {reason: 'timeout'} | {reason: 'failed'; subtitle?: string};

const errorDataSchema = z.union([
	z.object({
		title: z.enum(['DEADLINE_EXCEEDED', 'TASK_PROCESSING_TIMEOUT']),
	}),
	z.object({
		message: z.string().regex(/(DEADLINE_EXCEEDED|TASK_PROCESSING_TIMEOUT)/),
	}),
]);

const isTaskTimeoutError = (errorData: unknown): boolean => {
	const {success} = errorDataSchema.safeParse(errorData);

	return success;
};

async function getTaskActionFailure(error: RequestError, action: TaskAction): Promise<TaskActionFailure> {
	const failure = parseRequestError(error);
	if (failure?.kind === 'forbidden') {
		return {reason: 'failed', subtitle: t('tasklist.taskActionForbidden')};
	}
	if (!failure?.response) {
		return {reason: 'failed'};
	}

	const body = await readErrorBody(failure.response);
	if (isTaskTimeoutError(body)) {
		return {reason: 'timeout'};
	}
	return {reason: 'failed', subtitle: parseDenialReason(body, action)};
}

export {getTaskActionFailure, isTaskTimeoutError, type TaskActionFailure};
