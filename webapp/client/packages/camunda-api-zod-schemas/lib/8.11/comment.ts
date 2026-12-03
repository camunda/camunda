/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {API_VERSION, type Endpoint} from './common';
import {commentCreationInstructionSchema} from './gen/zod/commentCreationInstructionSchema';
import {commentCreationResultSchema} from './gen/zod/commentCreationResultSchema';
import {commentCreatorTypeEnumSchema} from './gen/zod/commentCreatorTypeEnumSchema';
import {commentFilterSchema as genCommentFilterSchema} from './gen/zod/commentFilterSchema';
import {commentResultSchema} from './gen/zod/commentResultSchema';
import {commentSearchQueryResultSchema} from './gen/zod/commentSearchQueryResultSchema';
import {commentSearchQuerySchema} from './gen/zod/commentSearchQuerySchema';
import {commentSearchQuerySortRequestSchema} from './gen/zod/commentSearchQuerySortRequestSchema';
import type {CommentCreationInstruction} from './gen/types/CommentCreationInstruction';
import type {CommentCreationResult} from './gen/types/CommentCreationResult';
import type {CommentCreatorTypeEnumKey} from './gen/types/CommentCreatorTypeEnum';
import type {CommentFilter as GenCommentFilter} from './gen/types/CommentFilter';
import type {CommentResult} from './gen/types/CommentResult';
import type {CommentSearchQuery} from './gen/types/CommentSearchQuery';
import type {CommentSearchQueryResult} from './gen/types/CommentSearchQueryResult';
import type {CommentSearchQuerySortRequestFieldEnumKey} from './gen/types/CommentSearchQuerySortRequest';

/** The engine rejects longer comments. */
const COMMENT_CONTENT_MAX_LENGTH = 10000;

const commentCreatorTypeSchema = commentCreatorTypeEnumSchema;
type CommentCreatorType = CommentCreatorTypeEnumKey;

// Named after the process instance, so it does not clash with the DOM `Comment` type.
const processInstanceCommentSchema = commentResultSchema;
type ProcessInstanceComment = CommentResult;

const commentFilterSchema = genCommentFilterSchema;
type CommentFilter = GenCommentFilter;

const commentSortFieldEnum = commentSearchQuerySortRequestSchema.shape.field;
type CommentSortField = CommentSearchQuerySortRequestFieldEnumKey;

const createProcessInstanceCommentRequestBodySchema = commentCreationInstructionSchema;
type CreateProcessInstanceCommentRequestBody = CommentCreationInstruction;

const createProcessInstanceCommentResponseBodySchema = commentCreationResultSchema;
type CreateProcessInstanceCommentResponseBody = CommentCreationResult;

const queryProcessInstanceCommentsRequestBodySchema = commentSearchQuerySchema;
type QueryProcessInstanceCommentsRequestBody = CommentSearchQuery;

const queryProcessInstanceCommentsResponseBodySchema = commentSearchQueryResultSchema;
type QueryProcessInstanceCommentsResponseBody = CommentSearchQueryResult;

const createProcessInstanceComment = {
	method: 'POST',
	getUrl: ({processInstanceKey}) => `/${API_VERSION}/process-instances/${processInstanceKey}/comments` as const,
} as const satisfies Endpoint<Pick<ProcessInstanceComment, 'processInstanceKey'>>;

const queryProcessInstanceComments = {
	method: 'POST',
	getUrl: ({processInstanceKey}) => `/${API_VERSION}/process-instances/${processInstanceKey}/comments/search` as const,
} as const satisfies Endpoint<Pick<ProcessInstanceComment, 'processInstanceKey'>>;

export {
	COMMENT_CONTENT_MAX_LENGTH,
	commentCreatorTypeSchema,
	processInstanceCommentSchema,
	commentFilterSchema,
	commentSortFieldEnum,
	createProcessInstanceCommentRequestBodySchema,
	createProcessInstanceCommentResponseBodySchema,
	queryProcessInstanceCommentsRequestBodySchema,
	queryProcessInstanceCommentsResponseBodySchema,
	createProcessInstanceComment,
	queryProcessInstanceComments,
};

export type {
	ProcessInstanceComment,
	CommentCreatorType,
	CommentFilter,
	CommentSortField,
	CreateProcessInstanceCommentRequestBody,
	CreateProcessInstanceCommentResponseBody,
	QueryProcessInstanceCommentsRequestBody,
	QueryProcessInstanceCommentsResponseBody,
};
