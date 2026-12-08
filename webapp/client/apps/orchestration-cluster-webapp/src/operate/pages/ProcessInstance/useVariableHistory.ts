/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback} from 'react';
import {useInfiniteQuery, useQuery} from '@tanstack/react-query';
import {useNavigate} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {useDiagramXml} from '#/operate/pages/Processes/useDiagramXml';
import {getElementName} from '#/operate/pages/Processes/getElementName';
import {isInstanceRunning} from '#/operate/shared/utils/processInstance';
import {ForbiddenError} from '#/shared/errors';
import {useProcessInstancePage} from './useProcessInstancePage';
import {useVariableHistoryContext} from './useVariableHistoryContext';
import {variableQuery} from './variables.queries';
import {POLLING_INTERVAL_MS} from './processInstance.queries';
import {variableHistoryQuery, variableScopeElementInstanceQuery} from './variableHistory.queries';

function useVariableHistory(variableKey: string) {
	const {t} = useTranslation();
	const navigate = useNavigate();
	const {processInstanceId, processInstance, search} = useProcessInstancePage();
	const {returnFocusToRef} = useVariableHistoryContext();
	const order = search.variableHistorySort ?? 'DESC';
	const isPolling = isInstanceRunning(processInstance);
	const variable = useQuery({...variableQuery(variableKey), refetchInterval: isPolling ? POLLING_INTERVAL_MS : false});
	const scopeKey = variable.data?.scopeKey ?? null;
	const isGlobal = scopeKey === processInstanceId;
	const scopeElementInstance = useQuery(variableScopeElementInstanceQuery(isGlobal ? null : scopeKey));
	const {data: diagram} = useDiagramXml(processInstance.processDefinitionKey);
	const history = useInfiniteQuery(
		variableHistoryQuery({processInstanceKey: processInstanceId, variableKey, order, isPolling}),
	);
	const items = history.data?.pages.flatMap((page) => page.items) ?? [];
	const lastPage = history.data?.pages.at(-1);
	const totalItems = lastPage?.page.totalItems ?? 0;
	const hasData = history.data !== undefined;
	const businessObjects = diagram?.businessObjects;
	const resolveElementName = useCallback(
		(elementId: string) => getElementName({businessObjects, elementId}),
		[businessObjects],
	);
	const scopeElementId = scopeElementInstance.data?.elementId;

	return {
		name: variable.data?.name ?? items[0]?.name ?? '',
		currentValue: variable.data?.value,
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
						{loaded: items.length, count: totalItems},
					),
		order,
		sortLabel: t(
			order === 'DESC'
				? 'operate.processInstance.variableHistory.sortByTimeLatestFirst'
				: 'operate.processInstance.variableHistory.sortByTimeOldestFirst',
		),
		toggleSort: () =>
			void navigate({
				to: '.',
				search: (current) => ({...current, variableHistorySort: order === 'DESC' ? 'ASC' : 'DESC'}),
			}),
		items,
		resolveElementName,
		isLoading: history.isLoading,
		isForbidden: !hasData && history.error instanceof ForbiddenError,
		hasLoadError: !hasData && history.error !== null,
		inlineError:
			hasData && history.error !== null
				? t(
						history.isFetchNextPageError
							? 'operate.processInstance.variableHistory.loadMoreError'
							: 'operate.processInstance.variableHistory.refreshError',
					)
				: null,
		retry: () => void (history.isFetchNextPageError ? history.fetchNextPage() : history.refetch()),
		hasNextPage: history.hasNextPage,
		isFetchingNextPage: history.isFetchingNextPage,
		fetchNextPage: () => {
			if (history.hasNextPage && !history.isFetchingNextPage && history.error === null) {
				void history.fetchNextPage();
			}
		},
		back: () => {
			returnFocusToRef.current = variableKey;
			void navigate({
				to: '.',
				search: (current) => ({
					...current,
					variableHistory: undefined,
					variableHistorySort: undefined,
				}),
			});
		},
	};
}

export {useVariableHistory};
