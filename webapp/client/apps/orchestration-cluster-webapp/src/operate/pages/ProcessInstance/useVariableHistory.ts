/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useMemo} from 'react';
import {useInfiniteQuery, useQuery} from '@tanstack/react-query';
import {useNavigate} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {useDiagramXml} from '#/operate/pages/Processes/useDiagramXml';
import {getElementName} from '#/operate/pages/Processes/getElementName';
import {isInstanceRunning} from '#/operate/shared/utils/processInstance';
import {ForbiddenError} from '#/shared/errors';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {useProcessInstancePage} from './useProcessInstancePage';
import {variableQuery} from './variables.queries';
import {POLLING_INTERVAL_MS} from './processInstance.queries';
import {
	variableHistoryOldestItemQuery,
	variableHistoryQuery,
	variableScopeElementInstanceQuery,
} from './variableHistory.queries';
import {useVariableHistoryContext} from './useVariableHistoryContext';
import {getGapReason} from './getGapReason';

function useVariableHistory(variableKey: string) {
	const {setExpandedRows, scrollPositionRef, origin, clearPreview} = useVariableHistoryContext();
	const {t, i18n} = useTranslation();
	const navigate = useNavigate();
	const {processInstanceId, processInstance, search} = useProcessInstancePage();
	const {variableHistoryElementId, variableHistoryElementInstanceKey, elementId: selectedElementId} = search;
	const selectedElementInstanceKey = search.elementInstanceKey;
	const elementFilter =
		variableHistoryElementInstanceKey !== undefined
			? {elementInstanceKey: variableHistoryElementInstanceKey}
			: variableHistoryElementId !== undefined
				? {elementId: variableHistoryElementId}
				: {};
	const hasElementFilter = variableHistoryElementId !== undefined || variableHistoryElementInstanceKey !== undefined;
	const isSelectionFiltered =
		selectedElementInstanceKey === undefined
			? variableHistoryElementInstanceKey === undefined && variableHistoryElementId === selectedElementId
			: variableHistoryElementInstanceKey === selectedElementInstanceKey;
	const order = search.variableHistorySort ?? 'DESC';
	const isPolling = isInstanceRunning(processInstance);
	const variable = useQuery({
		...variableQuery(variableKey),
		refetchInterval: ({state}) => (isPolling && state.data !== undefined ? POLLING_INTERVAL_MS : false),
	});
	const isVariableForbidden = variable.error instanceof ForbiddenError;
	const currentVariable = isVariableForbidden ? undefined : variable.data;
	const scopeKey = currentVariable?.scopeKey ?? null;
	const isGlobal = scopeKey === processInstanceId;
	const scopeElementInstance = useQuery({
		...variableScopeElementInstanceQuery(isGlobal ? null : scopeKey),
		refetchOnMount: ({state}) => (state.data?.state === 'ACTIVE' ? 'always' : false),
		refetchInterval: ({state}) => (isPolling && state.data?.state === 'ACTIVE' ? POLLING_INTERVAL_MS : false),
	});
	const filterElementInstance = useQuery(variableScopeElementInstanceQuery(variableHistoryElementInstanceKey ?? null));
	const {data: diagram} = useDiagramXml(processInstance.processDefinitionKey);
	const history = useInfiniteQuery(
		variableHistoryQuery({processInstanceKey: processInstanceId, variableKey, elementFilter, order, isPolling}),
	);
	const oldestUnfilteredItem = useQuery({
		...variableHistoryOldestItemQuery({processInstanceKey: processInstanceId, variableKey, isPolling}),
		enabled: hasElementFilter,
	});
	const oppositeOrder = order === 'DESC' ? 'ASC' : 'DESC';
	const previousOrder = useInfiniteQuery({
		...variableHistoryQuery({
			processInstanceKey: processInstanceId,
			variableKey,
			elementFilter,
			order: oppositeOrder,
			isPolling: false,
		}),
		enabled: false,
	});
	const isForbidden = history.error instanceof ForbiddenError;
	const previousData = previousOrder.error instanceof ForbiddenError ? undefined : previousOrder.data;
	const data = isForbidden ? undefined : (history.data ?? previousData);
	const isPreviousOrder = history.data === undefined && data !== undefined;
	const displayedQuery = isPreviousOrder ? previousOrder : history;
	const displayedOrder = isPreviousOrder ? oppositeOrder : order;
	const items = useMemo(() => data?.pages.flatMap((page) => page.items) ?? [], [data]);
	const lastPage = data?.pages.at(-1);
	const displayedHasNextPage = displayedQuery.hasNextPage ?? false;
	const oldestDisplayedItem = displayedOrder === 'ASC' ? items[0] : items.at(-1);
	const oldestItem = hasElementFilter ? (oldestUnfilteredItem.data ?? undefined) : oldestDisplayedItem;
	const shouldShowMarkerAtBoundary = displayedOrder === 'ASC' || !displayedHasNextPage;
	const isShowingPreviousOrderTemporarily = isPreviousOrder && !history.isError;
	const hasGap =
		items.length > 0 &&
		!history.isPlaceholderData &&
		!isShowingPreviousOrderTemporarily &&
		shouldShowMarkerAtBoundary &&
		oldestItem?.operationType === 'UPDATE';
	const nextPageCursor = displayedHasNextPage ? (lastPage?.page.endCursor ?? null) : null;
	const isSortPending = (isPreviousOrder || history.isPlaceholderData) && (!history.isError || history.isFetching);
	const totalItems = lastPage?.page.totalItems ?? 0;
	const businessObjects = diagram?.businessObjects;
	const resolveElementName = useCallback(
		(elementId: string) => getElementName({businessObjects, elementId}),
		[businessObjects],
	);
	const scopeElementId = scopeElementInstance.data?.elementId;
	const isScopeActive = isGlobal || scopeElementInstance.data?.state === 'ACTIVE';
	const canEditCurrentVariable =
		isScopeActive &&
		(processInstance.state === 'SUSPENDED'
			? scopeElementInstance.data?.type !== 'USER_TASK'
			: processInstance.state === 'ACTIVE');
	const variableHistoryConfiguration = getClientConfig().variableHistory;
	const hasUnrecordedSources = Object.values(variableHistoryConfiguration ?? {}).includes(false);
	const forbiddenInfo = t('operate.processInstance.variableHistory.forbiddenInfo', {
		process: processInstance.processDefinitionName ?? processInstance.processDefinitionId,
	});
	const filterLabel =
		variableHistoryElementInstanceKey !== undefined
			? filterElementInstance.data === undefined
				? variableHistoryElementInstanceKey
				: resolveElementName(filterElementInstance.data.elementId)
			: variableHistoryElementId === undefined
				? null
				: resolveElementName(variableHistoryElementId);

	return {
		name: currentVariable?.name ?? items[0]?.name ?? '',
		currentVariable,
		canEditCurrentVariable,
		isVariableLoading: variable.isLoading,
		variableError:
			variable.isError && !isVariableForbidden
				? t('operate.processInstance.variableHistory.currentVariableError')
				: null,
		isVariableForbidden,
		forbiddenInfo,
		retryVariable: () => void variable.refetch(),
		scopeLabel:
			scopeKey === null
				? undefined
				: isGlobal
					? t('operate.processInstance.variableHistory.scopeGlobal')
					: t('operate.processInstance.variableHistory.scopeLocal', {
							element: scopeElementId === undefined ? scopeKey : resolveElementName(scopeElementId),
						}),
		countLabel:
			items.length === 0
				? null
				: t(
						lastPage?.page.hasMoreTotalItems
							? 'operate.processInstance.variableHistory.countLowerBound'
							: 'operate.processInstance.variableHistory.count',
						{count: totalItems},
					),
		order: displayedOrder,
		sortLabel: t(
			displayedOrder === 'DESC'
				? 'operate.processInstance.variableHistory.sortByTimeLatestFirst'
				: 'operate.processInstance.variableHistory.sortByTimeOldestFirst',
		),
		toggleSort: () => {
			if (isPreviousOrder) {
				if (history.isError) {
					void history.refetch();
				}
				return;
			}
			void navigate({
				to: '.',
				search: (current) => ({...current, variableHistorySort: oppositeOrder}),
			});
		},
		items,
		hasElementFilter,
		hasGap,
		recordingNotice:
			hasGap || hasUnrecordedSources
				? getGapReason(t, i18n.language, variableHistoryConfiguration, i18n.resolvedLanguage)
				: null,
		previousValueLabel: t(
			hasUnrecordedSources
				? 'operate.processInstance.variableHistory.previousRecordedValue'
				: 'operate.processInstance.variableHistory.previousValue',
		),
		filterLabel,
		selectionLabel:
			selectedElementId === undefined || isSelectionFiltered ? null : resolveElementName(selectedElementId),
		filterBySelection: () => {
			if (selectedElementId !== undefined) {
				void navigate({
					to: '.',
					search: (current) => ({
						...current,
						variableHistoryElementId: selectedElementInstanceKey === undefined ? selectedElementId : undefined,
						variableHistoryElementInstanceKey: selectedElementInstanceKey,
					}),
				});
			}
		},
		removeFilter: () =>
			void navigate({
				to: '.',
				search: (current) => ({
					...current,
					variableHistoryElementId: undefined,
					variableHistoryElementInstanceKey: undefined,
				}),
			}),
		businessObjects,
		resolveElementName,
		isLoading: data === undefined && history.isLoading,
		isForbidden,
		hasLoadError: data === undefined && history.isError,
		inlineError:
			data !== undefined && history.isError
				? t(
						isPreviousOrder
							? 'operate.processInstance.variableHistory.sortError'
							: history.isFetchNextPageError
								? 'operate.processInstance.variableHistory.loadMoreError'
								: 'operate.processInstance.variableHistory.refreshError',
					)
				: null,
		retry: () => void (history.isFetchNextPageError ? history.fetchNextPage() : history.refetch()),
		hasNextPage: !isPreviousOrder && history.hasNextPage,
		nextPageCursor,
		isPlaceholderData: isSortPending,
		isFetchingNextPage: history.isFetchingNextPage,
		fetchNextPage: () => {
			if (!isPreviousOrder && history.hasNextPage && !history.isFetching && history.error === null) {
				void history.fetchNextPage();
			}
		},
		back: () => {
			setExpandedRows(null);
			scrollPositionRef.current = null;
			clearPreview();
			const originSelection = origin?.variableKey === variableKey ? origin.selection : {};
			void navigate({
				to: '.',
				search: (current) => ({
					...current,
					variableHistory: undefined,
					variableHistorySort: undefined,
					variableHistoryElementId: undefined,
					variableHistoryElementInstanceKey: undefined,
					...originSelection,
				}),
			});
		},
	};
}

export {useVariableHistory};
