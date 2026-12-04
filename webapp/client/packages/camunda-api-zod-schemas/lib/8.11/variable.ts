/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {API_VERSION, type Endpoint} from './common';
import {variableSearchQueryResultSchema} from './gen/zod/variableSearchQueryResultSchema';
import {variableSearchQuerySchema} from './gen/zod/variableSearchQuerySchema';
import {variableSearchResultSchema} from './gen/zod/variableSearchResultSchema';
import type {VariableSearchQuery} from './gen/types/VariableSearchQuery';
import type {VariableSearchQueryResult} from './gen/types/VariableSearchQueryResult';
import type {VariableSearchResult} from './gen/types/VariableSearchResult';
import {variableHistoryItemResultSchema} from './gen/zod/variableHistoryItemResultSchema';
import {variableHistoryItemSearchQueryResultSchema} from './gen/zod/variableHistoryItemSearchQueryResultSchema';
import {variableHistoryItemSearchQuerySchema} from './gen/zod/variableHistoryItemSearchQuerySchema';
import {variableHistoryItemSearchQuerySortRequestSchema} from './gen/zod/variableHistoryItemSearchQuerySortRequestSchema';
import {variableHistoryItemSearchResultSchema} from './gen/zod/variableHistoryItemSearchResultSchema';
import type {VariableHistoryItemActorTypeEnumKey} from './gen/types/VariableHistoryItemActorTypeEnum';
import type {VariableHistoryItemOperationTypeEnumKey} from './gen/types/VariableHistoryItemOperationTypeEnum';
import type {VariableHistoryItemResult} from './gen/types/VariableHistoryItemResult';
import type {VariableHistoryItemSearchQuery} from './gen/types/VariableHistoryItemSearchQuery';
import type {VariableHistoryItemSearchQueryResult} from './gen/types/VariableHistoryItemSearchQueryResult';
import type {VariableHistoryItemSearchResult} from './gen/types/VariableHistoryItemSearchResult';
import type {VariableHistoryItemVariableOperationTypeEnumKey} from './gen/types/VariableHistoryItemVariableOperationTypeEnum';

// The search result is used because it includes `isTruncated`. `GET /variables/{key}` returns `VariableResult`, which has no `isTruncated`.
const variableSchema = variableSearchResultSchema;
type Variable = VariableSearchResult;

const queryVariablesRequestBodySchema = variableSearchQuerySchema;
type QueryVariablesRequestBody = VariableSearchQuery;

const queryVariablesResponseBodySchema = variableSearchQueryResultSchema;
type QueryVariablesResponseBody = VariableSearchQueryResult;

const variableHistoryItemSchema = variableHistoryItemSearchResultSchema;
type VariableHistoryItem = VariableHistoryItemSearchResult;

const getVariableHistoryItemResponseBodySchema = variableHistoryItemResultSchema;
type GetVariableHistoryItemResponseBody = VariableHistoryItemResult;

const queryVariableHistoryRequestBodySchema = variableHistoryItemSearchQuerySchema;
type QueryVariableHistoryRequestBody = VariableHistoryItemSearchQuery;

const queryVariableHistoryResponseBodySchema = variableHistoryItemSearchQueryResultSchema;
type QueryVariableHistoryResponseBody = VariableHistoryItemSearchQueryResult;

const variableHistorySortFieldEnum = variableHistoryItemSearchQuerySortRequestSchema.shape.field;

type VariableHistoryOperationType = VariableHistoryItemOperationTypeEnumKey;
type VariableHistoryVariableOperationType = VariableHistoryItemVariableOperationTypeEnumKey;
type VariableHistoryActorType = VariableHistoryItemActorTypeEnumKey;

const getVariable = {
	method: 'GET',
	getUrl: ({variableKey}) => `/${API_VERSION}/variables/${variableKey}` as const,
} as const satisfies Endpoint<Pick<Variable, 'variableKey'>>;

const queryVariables = {
	method: 'POST',
	getUrl: ({truncateValues} = {}) =>
		`/${API_VERSION}/variables/search${truncateValues !== undefined ? `?truncateValues=${truncateValues}` : ''}` as const,
} as const satisfies Endpoint<{truncateValues?: boolean}>;

const getVariableHistoryItem = {
	method: 'GET',
	getUrl: ({variableHistoryItemKey}) => `/${API_VERSION}/variables/history/${variableHistoryItemKey}` as const,
} as const satisfies Endpoint<Pick<VariableHistoryItem, 'variableHistoryItemKey'>>;

const queryVariableHistory = {
	method: 'POST',
	getUrl: ({truncateValues} = {}) =>
		`/${API_VERSION}/variables/history/search${truncateValues !== undefined ? `?truncateValues=${truncateValues}` : ''}` as const,
} as const satisfies Endpoint<{truncateValues?: boolean}>;

export {
	getVariable,
	queryVariables,
	getVariableHistoryItem,
	queryVariableHistory,
	variableSchema,
	queryVariablesRequestBodySchema,
	queryVariablesResponseBodySchema,
	variableHistoryItemSchema,
	getVariableHistoryItemResponseBodySchema,
	queryVariableHistoryRequestBodySchema,
	queryVariableHistoryResponseBodySchema,
	variableHistorySortFieldEnum,
};

export type {
	Variable,
	QueryVariablesRequestBody,
	QueryVariablesResponseBody,
	VariableHistoryItem,
	GetVariableHistoryItemResponseBody,
	QueryVariableHistoryRequestBody,
	QueryVariableHistoryResponseBody,
	VariableHistoryOperationType,
	VariableHistoryVariableOperationType,
	VariableHistoryActorType,
};
