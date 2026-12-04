/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useInfiniteQuery, useQuery} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import {useDiagramXml} from '#/operate/pages/Processes/useDiagramXml';
import {getElementName} from '#/operate/pages/Processes/getElementName';
import {isInstanceRunning} from '#/operate/shared/utils/processInstance';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {ForbiddenError} from '#/shared/errors';
import {useProcessInstancePage} from './useProcessInstancePage';
import {useVariableHistoryNavigation} from './useVariableHistoryNavigation';
import {getVariableHistorySortOrder} from './getVariableHistorySortOrder';
import {getUnrecordedSourcesMessage} from './getUnrecordedSourcesMessage';
import {variableQuery} from './variables.queries';
import {POLLING_INTERVAL_MS} from './processInstance.queries';
import {variableHistoryQuery, variableScopeElementInstanceQuery} from './variableHistory.queries';

function useVariableHistory(variableKey: string) {
	const {t, i18n} = useTranslation();
	const {processInstanceId, processInstance, search} = useProcessInstancePage();
	const {closeHistory, filterHistory, removeHistoryFilter} = useVariableHistoryNavigation();
	const {historyElementId, historyElementInstanceKey, elementId: selectedElementId} = search;
	const selectedElementInstanceKey = search.elementInstanceKey ?? null;
	const elementFilter =
		historyElementInstanceKey !== undefined
			? {elementInstanceKey: historyElementInstanceKey}
			: historyElementId !== undefined
				? {elementId: historyElementId}
				: {};
	const isSelectionFiltered =
		selectedElementInstanceKey === null
			? historyElementInstanceKey === undefined && historyElementId === selectedElementId
			: historyElementInstanceKey === selectedElementInstanceKey;
	const order = getVariableHistorySortOrder(search.sort) ?? 'DESC';
	const isPolling = isInstanceRunning(processInstance);
	const variable = useQuery({...variableQuery(variableKey), refetchInterval: isPolling ? POLLING_INTERVAL_MS : false});
	const scopeKey = variable.data?.scopeKey ?? null;
	const isGlobal = scopeKey === processInstanceId;
	const scopeElementInstance = useQuery(variableScopeElementInstanceQuery(isGlobal ? null : scopeKey));
	const filterElementInstance = useQuery(variableScopeElementInstanceQuery(historyElementInstanceKey ?? null));
	const {data: diagram} = useDiagramXml(processInstance.processDefinitionKey);
	const history = useInfiniteQuery(
		variableHistoryQuery({processInstanceKey: processInstanceId, variableKey, elementFilter, order, isPolling}),
	);
	const items = history.data?.pages.flatMap((page) => page.items) ?? [];
	const lastPage = history.data?.pages.at(-1);
	const oldestItem = order === 'ASC' ? items[0] : history.hasNextPage ? undefined : items.at(-1);
	const businessObjects = diagram?.businessObjects;
	const resolveElementName = (elementId: string) => getElementName({businessObjects, elementId});
	const scopeElementId = scopeElementInstance.data?.elementId;
	const filterLabel =
		historyElementInstanceKey !== undefined
			? filterElementInstance.data === undefined
				? historyElementInstanceKey
				: resolveElementName(filterElementInstance.data.elementId)
			: historyElementId === undefined
				? null
				: resolveElementName(historyElementId);

	return {
		name: variable.data?.name ?? history.data?.pages[0]?.items[0]?.name ?? '',
		currentValue: variable.data?.value,
		scopeLabel:
			scopeKey === null
				? undefined
				: isGlobal
					? t('operate.processInstance.variableHistory.scopeGlobal')
					: t('operate.processInstance.variableHistory.scopeLocal', {
							element: scopeElementId === undefined ? scopeKey : resolveElementName(scopeElementId),
						}),
		order,
		listKey: [order, historyElementId ?? '', historyElementInstanceKey ?? ''].join(':'),
		items,
		totalItems: lastPage?.page.totalItems ?? 0,
		hasMoreTotalItems: lastPage?.page.hasMoreTotalItems ?? false,
		hasGap: filterLabel === null && oldestItem?.operationType === 'UPDATE',
		filterLabel,
		selectionLabel:
			selectedElementId === undefined || isSelectionFiltered ? null : resolveElementName(selectedElementId),
		filterBySelection: () => {
			if (selectedElementId !== undefined) {
				filterHistory({elementId: selectedElementId, elementInstanceKey: selectedElementInstanceKey});
			}
		},
		removeFilter: removeHistoryFilter,
		unrecordedSourcesMessage: getUnrecordedSourcesMessage(t, i18n.language, getClientConfig().variableHistory),
		businessObjects,
		resolveElementName,
		isLoading: history.isLoading,
		error: history.error,
		isForbidden: history.error instanceof ForbiddenError,
		retry: () => void history.refetch(),
		hasNextPage: history.hasNextPage,
		isFetchingNextPage: history.isFetchingNextPage,
		fetchNextPage: () => {
			if (history.hasNextPage && !history.isFetchingNextPage) {
				void history.fetchNextPage();
			}
		},
		back: () => closeHistory(variableKey),
	};
}

export {useVariableHistory};
