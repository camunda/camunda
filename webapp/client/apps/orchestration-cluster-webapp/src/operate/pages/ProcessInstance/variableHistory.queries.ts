/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {infiniteQueryOptions, queryOptions, skipToken} from '@tanstack/react-query';
import type {
	ElementInstance,
	GetVariableHistoryItemResponseBody,
	QuerySortOrder,
	QueryVariableHistoryResponseBody,
	VariableHistoryItem,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {ForbiddenError} from '#/shared/errors';
import {endpoints} from '#/shared/http/endpoints';
import {POLLING_INTERVAL_MS, instanceRequest} from './processInstance.queries';
import {variableQueryKeys} from './variables.queries';
import {PARENT_CALL_ACTIVITY_INPUT} from './getVariableHistoryElementId';

const VARIABLE_HISTORY_PAGE_SIZE = 50;

function variableHistoryQuery({
	processInstanceKey,
	variableKey,
	elementFilter,
	order,
	isPolling,
}: {
	processInstanceKey: string;
	variableKey: string;
	elementFilter: {elementId?: string; elementInstanceKey?: string};
	order: QuerySortOrder;
	isPolling: boolean;
}) {
	return infiniteQueryOptions({
		queryKey: [
			...variableQueryKeys.instanceVariables(processInstanceKey),
			'history',
			variableKey,
			elementFilter,
			order,
		] as const,
		queryFn: ({pageParam, signal}) =>
			instanceRequest<QueryVariableHistoryResponseBody>(
				endpoints.queryVariableHistory({
					truncateValues: true,
					filter: {
						variableKey,
						...elementFilter,
						...(elementFilter.elementId !== undefined && elementFilter.elementInstanceKey === undefined
							? {variableOperationType: {$neq: PARENT_CALL_ACTIVITY_INPUT}}
							: {}),
					},
					sort: [{field: 'variableHistoryItemKey', order}],
					page:
						pageParam === null
							? {limit: VARIABLE_HISTORY_PAGE_SIZE}
							: {after: pageParam, limit: VARIABLE_HISTORY_PAGE_SIZE},
				}),
				signal,
			),
		initialPageParam: null as string | null,
		getNextPageParam: (lastPage, allPages) => {
			const loadedItems = allPages.reduce((count, page) => count + page.items.length, 0);
			const hasMoreItems = lastPage.page.hasMoreTotalItems || loadedItems < lastPage.page.totalItems;
			return lastPage.items.length === 0 || lastPage.page.endCursor === null || !hasMoreItems
				? undefined
				: lastPage.page.endCursor;
		},
		retry: (failureCount, error) => !(error instanceof ForbiddenError) && failureCount < 3,
		refetchInterval: ({state}) => (isPolling && state.data !== undefined ? POLLING_INTERVAL_MS : false),
	});
}

function variableHistoryItemQuery(variableHistoryItemKey: string | null) {
	return queryOptions<GetVariableHistoryItemResponseBody>({
		queryKey: ['variableHistoryItem', variableHistoryItemKey] as const,
		queryFn:
			variableHistoryItemKey !== null
				? ({signal}) =>
						instanceRequest<GetVariableHistoryItemResponseBody>(
							endpoints.getVariableHistoryItem(variableHistoryItemKey),
							signal,
						)
				: skipToken,
		staleTime: Infinity,
		retry: (failureCount, error) => !(error instanceof ForbiddenError) && failureCount < 3,
	});
}

function previousVariableHistoryItemQuery({
	variableHistoryItemKey,
	variableKey,
	after,
}: {
	variableHistoryItemKey: string;
	variableKey: string;
	after: string | null;
}) {
	return queryOptions<VariableHistoryItem | null>({
		queryKey: ['variableHistoryPrevious', variableKey, variableHistoryItemKey, after] as const,
		queryFn:
			after === null
				? skipToken
				: async ({signal}) => {
						const {items} = await instanceRequest<QueryVariableHistoryResponseBody>(
							endpoints.queryVariableHistory({
								truncateValues: false,
								filter: {variableKey},
								sort: [{field: 'variableHistoryItemKey', order: 'DESC'}],
								page: {after, limit: 1},
							}),
							signal,
						);
						return items[0] ?? null;
					},
		staleTime: Infinity,
		retry: (failureCount, error) => !(error instanceof ForbiddenError) && failureCount < 3,
	});
}

function variableHistoryAnchorCursorQuery({
	variableHistoryItemKey,
	variableKey,
	resolve,
}: {
	variableHistoryItemKey: string;
	variableKey: string;
	resolve: boolean;
}) {
	return queryOptions<string | null>({
		queryKey: ['variableHistoryAnchorCursor', variableKey, variableHistoryItemKey, resolve] as const,
		queryFn: !resolve
			? skipToken
			: async ({signal}) => {
					const response = await instanceRequest<QueryVariableHistoryResponseBody>(
						endpoints.queryVariableHistory({
							truncateValues: true,
							filter: {variableKey, variableHistoryItemKey},
							sort: [{field: 'variableHistoryItemKey', order: 'DESC'}],
							page: {limit: 1},
						}),
						signal,
					);
					return response.items.length === 0 ? null : response.page.endCursor;
				},
		staleTime: Infinity,
		retry: (failureCount, error) => !(error instanceof ForbiddenError) && failureCount < 3,
	});
}

function variableHistoryOldestItemQuery({
	processInstanceKey,
	variableKey,
	isPolling,
}: {
	processInstanceKey: string;
	variableKey: string;
	isPolling: boolean;
}) {
	return queryOptions<VariableHistoryItem | null>({
		queryKey: [...variableQueryKeys.instanceVariables(processInstanceKey), 'history-oldest', variableKey] as const,
		queryFn: async ({signal}) => {
			const {items} = await instanceRequest<QueryVariableHistoryResponseBody>(
				endpoints.queryVariableHistory({
					truncateValues: true,
					filter: {variableKey},
					sort: [{field: 'variableHistoryItemKey', order: 'ASC'}],
					page: {limit: 1},
				}),
				signal,
			);
			return items[0] ?? null;
		},
		retry: (failureCount, error) => !(error instanceof ForbiddenError) && failureCount < 3,
		refetchInterval: isPolling ? POLLING_INTERVAL_MS : false,
	});
}

function variableScopeElementInstanceQuery(elementInstanceKey: string | null) {
	return queryOptions({
		queryKey: ['variableHistoryScope', elementInstanceKey] as const,
		queryFn:
			elementInstanceKey === null
				? skipToken
				: ({signal}) => instanceRequest<ElementInstance>(endpoints.getElementInstance(elementInstanceKey), signal),
		staleTime: Infinity,
	});
}

export {
	variableHistoryAnchorCursorQuery,
	variableHistoryQuery,
	variableHistoryItemQuery,
	variableHistoryOldestItemQuery,
	previousVariableHistoryItemQuery,
	variableScopeElementInstanceQuery,
};
