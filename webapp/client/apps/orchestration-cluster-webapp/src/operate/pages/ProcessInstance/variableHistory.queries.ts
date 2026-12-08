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

const VARIABLE_HISTORY_PAGE_SIZE = 50;

function variableHistoryQuery({
	processInstanceKey,
	variableKey,
	order,
	isPolling,
}: {
	processInstanceKey: string;
	variableKey: string;
	order: QuerySortOrder;
	isPolling: boolean;
}) {
	return infiniteQueryOptions({
		queryKey: [...variableQueryKeys.instanceVariables(processInstanceKey), 'history', variableKey, order] as const,
		queryFn: ({pageParam, signal}) =>
			instanceRequest<QueryVariableHistoryResponseBody>(
				endpoints.queryVariableHistory({
					truncateValues: true,
					filter: {variableKey},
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
		refetchInterval: isPolling ? POLLING_INTERVAL_MS : false,
	});
}

function variableHistoryItemQuery({variableHistoryItemKey, isTruncated}: VariableHistoryItem) {
	return queryOptions({
		queryKey: ['variableHistoryItem', variableHistoryItemKey] as const,
		queryFn: isTruncated
			? ({signal}) =>
					instanceRequest<GetVariableHistoryItemResponseBody>(
						endpoints.getVariableHistoryItem(variableHistoryItemKey),
						signal,
					)
			: skipToken,
		staleTime: Infinity,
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

export {variableHistoryQuery, variableHistoryItemQuery, variableScopeElementInstanceQuery};
