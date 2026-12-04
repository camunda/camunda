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

const variableHistoryQueryKeys = {
	variable: (processInstanceKey: string, variableKey: string) =>
		[...variableQueryKeys.instanceVariables(processInstanceKey), 'history', variableKey] as const,
	item: (variableHistoryItemKey: string) => ['variableHistoryItem', variableHistoryItemKey] as const,
	elementInstance: (elementInstanceKey: string) => ['variableHistoryScope', elementInstanceKey] as const,
};

type VariableHistoryElementFilter = {elementId?: string; elementInstanceKey?: string};

function getVariableHistoryPage({
	variableKey,
	elementFilter,
	order,
	after,
	signal,
}: {
	variableKey: string;
	elementFilter: VariableHistoryElementFilter;
	order: QuerySortOrder;
	after: string | null;
	signal: AbortSignal;
}) {
	return instanceRequest<QueryVariableHistoryResponseBody>(
		endpoints.queryVariableHistory({
			truncateValues: true,
			filter: {variableKey, ...elementFilter},
			sort: [{field: 'variableHistoryItemKey', order}],
			page: after === null ? {limit: VARIABLE_HISTORY_PAGE_SIZE} : {after, limit: VARIABLE_HISTORY_PAGE_SIZE},
		}),
		signal,
	);
}

function getNextCursor(page: QueryVariableHistoryResponseBody, loadedCount: number) {
	const hasMoreItems = page.page.hasMoreTotalItems || loadedCount < page.page.totalItems;
	return page.items.length === 0 || page.page.endCursor === null || !hasMoreItems ? undefined : page.page.endCursor;
}

async function getAllVariableHistoryItems(
	variableKey: string,
	signal: AbortSignal,
	after: string | null = null,
	loaded: VariableHistoryItem[] = [],
): Promise<VariableHistoryItem[]> {
	const page = await getVariableHistoryPage({variableKey, elementFilter: {}, order: 'ASC', after, signal});
	const items = [...loaded, ...page.items];
	const cursor = getNextCursor(page, items.length);
	return cursor === undefined ? items : getAllVariableHistoryItems(variableKey, signal, cursor, items);
}

function variableHistoryQuery({
	processInstanceKey,
	variableKey,
	elementFilter,
	order,
	isPolling,
}: {
	processInstanceKey: string;
	variableKey: string;
	elementFilter: VariableHistoryElementFilter;
	order: QuerySortOrder;
	isPolling: boolean;
}) {
	return infiniteQueryOptions({
		queryKey: [
			...variableHistoryQueryKeys.variable(processInstanceKey, variableKey),
			'list',
			order,
			elementFilter,
		] as const,
		queryFn: ({pageParam, signal}) =>
			getVariableHistoryPage({variableKey, elementFilter, order, after: pageParam, signal}),
		initialPageParam: null as string | null,
		getNextPageParam: (lastPage, allPages) =>
			getNextCursor(
				lastPage,
				new Set(allPages.flatMap(({items}) => items.map((item) => item.variableHistoryItemKey))).size,
			),
		refetchInterval: isPolling ? POLLING_INTERVAL_MS : false,
	});
}

function allVariableHistoryQuery({processInstanceKey, variableKey}: {processInstanceKey: string; variableKey: string}) {
	return queryOptions({
		queryKey: [...variableHistoryQueryKeys.variable(processInstanceKey, variableKey), 'all'] as const,
		queryFn: ({signal}) => getAllVariableHistoryItems(variableKey, signal),
	});
}

function variableHistoryItemQuery(variableHistoryItemKey: string | null) {
	return queryOptions({
		queryKey: variableHistoryQueryKeys.item(variableHistoryItemKey ?? ''),
		queryFn:
			variableHistoryItemKey === null
				? skipToken
				: ({signal}) =>
						instanceRequest<GetVariableHistoryItemResponseBody>(
							endpoints.getVariableHistoryItem({variableHistoryItemKey}),
							signal,
						),
		staleTime: Infinity,
		retry: (failureCount, error) => !(error instanceof ForbiddenError) && failureCount < 3,
	});
}

function variableScopeElementInstanceQuery(elementInstanceKey: string | null) {
	return queryOptions({
		queryKey: variableHistoryQueryKeys.elementInstance(elementInstanceKey ?? ''),
		queryFn:
			elementInstanceKey === null
				? skipToken
				: ({signal}) => instanceRequest<ElementInstance>(endpoints.getElementInstance(elementInstanceKey), signal),
		staleTime: Infinity,
	});
}

export {variableHistoryQuery, allVariableHistoryQuery, variableHistoryItemQuery, variableScopeElementInstanceQuery};
