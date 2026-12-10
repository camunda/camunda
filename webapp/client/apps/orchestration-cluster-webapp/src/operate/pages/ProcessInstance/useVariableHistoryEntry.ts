/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useQuery} from '@tanstack/react-query';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {ForbiddenError} from '#/shared/errors';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';
import {useProcessInstancePage} from './useProcessInstancePage';
import {
	previousVariableHistoryItemQuery,
	variableHistoryAnchorCursorQuery,
	variableHistoryItemQuery,
} from './variableHistory.queries';

type Params = {
	item: VariableHistoryItem;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	nextPageCursor: string | null;
	isPlaceholderData: boolean;
	isElementFiltered: boolean;
};

function useVariableHistoryEntry({item, items, order, nextPageCursor, isPlaceholderData, isElementFiltered}: Params) {
	const {search} = useProcessInstancePage();
	const hasElementFilterInSearch =
		search.variableHistoryElementId !== undefined || search.variableHistoryElementInstanceKey !== undefined;
	const index = items.findIndex(({variableHistoryItemKey}) => variableHistoryItemKey === item.variableHistoryItemKey);
	const neighbourIndex = order === 'DESC' ? index + 1 : index - 1;
	const neighbour = index === -1 || neighbourIndex < 0 ? undefined : items[neighbourIndex];
	const needsBoundarySearch =
		!isPlaceholderData && order === 'DESC' && index !== -1 && neighbour === undefined && nextPageCursor !== null;
	const shouldResolveFromUnfiltered = (isElementFiltered || hasElementFilterInSearch) && !isPlaceholderData;
	const anchorCursorSearch = useQuery(
		variableHistoryAnchorCursorQuery({
			variableHistoryItemKey: item.variableHistoryItemKey,
			variableKey: item.variableKey,
			resolve: shouldResolveFromUnfiltered,
		}),
	);
	const isAnchorPending =
		shouldResolveFromUnfiltered && !anchorCursorSearch.isError && anchorCursorSearch.data === undefined;
	const previousCursor = isElementFiltered
		? (anchorCursorSearch.data ?? null)
		: needsBoundarySearch
			? nextPageCursor
			: null;
	const previousSearch = useQuery(
		previousVariableHistoryItemQuery({
			variableHistoryItemKey: item.variableHistoryItemKey,
			variableKey: item.variableKey,
			after: previousCursor,
			excludeCallActivityInput:
				isElementFiltered &&
				search.variableHistoryElementId !== undefined &&
				search.variableHistoryElementInstanceKey === undefined,
		}),
	);
	const previousItem: VariableHistoryItem | null | undefined = isPlaceholderData
		? undefined
		: isAnchorPending
			? undefined
			: !isElementFiltered && neighbour !== undefined
				? neighbour
				: previousCursor !== null
					? previousSearch.data
					: null;
	const isCurrentTruncated = !isPlaceholderData && item.isTruncated;
	const isPreviousTruncated = previousItem?.isTruncated ?? false;
	const current = useQuery(variableHistoryItemQuery(isCurrentTruncated ? item.variableHistoryItemKey : null));
	const previous = useQuery(
		variableHistoryItemQuery(isPreviousTruncated ? (previousItem?.variableHistoryItemKey ?? null) : null),
	);
	const activeQueries = [
		...(shouldResolveFromUnfiltered ? [anchorCursorSearch] : []),
		...(previousCursor !== null ? [previousSearch] : []),
		...(isCurrentTruncated ? [current] : []),
		...(isPreviousTruncated ? [previous] : []),
	];
	const errors = activeQueries.map(({error}) => error).filter((error) => error !== null);
	const newValue = item.isTruncated ? current.data?.value : item.value;
	const previousValue: VariableHistoryPreviousValue | undefined =
		previousItem === undefined
			? undefined
			: previousItem === null
				? item.operationType === 'CREATE'
					? {kind: 'initial'}
					: {kind: 'notRecorded'}
				: isPreviousTruncated
					? previous.data === undefined || previous.data === null
						? undefined
						: {kind: 'value', value: previous.data.value}
					: {kind: 'value', value: previousItem.value};
	const retry = () => {
		activeQueries.filter(({isError}) => isError).forEach(({refetch}) => void refetch());
	};

	if (errors.some((error) => error instanceof ForbiddenError)) {
		return {status: 'forbidden' as const};
	}

	if (errors.length > 0) {
		return {status: 'error' as const, retry};
	}

	if (newValue === undefined || previousValue === undefined) {
		return {status: 'loading' as const};
	}

	return {status: 'ready' as const, newValue, previousValue};
}

export {useVariableHistoryEntry};
