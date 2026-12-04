/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useState} from 'react';
import {useQuery} from '@tanstack/react-query';
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {ForbiddenError} from '#/shared/errors';
import {useProcessInstancePage} from './useProcessInstancePage';
import {allVariableHistoryQuery, variableHistoryItemQuery} from './variableHistory.queries';

type PreviousValue = {kind: 'value'; value: string} | {kind: 'initial'} | {kind: 'notRecorded'};

function useVariableHistoryEntry(item: VariableHistoryItem) {
	const {processInstanceId} = useProcessInstancePage();
	const [expandedAt] = useState(() => Date.now());
	const allItems = useQuery(
		allVariableHistoryQuery({processInstanceKey: processInstanceId, variableKey: item.variableKey}),
	);
	const index =
		allItems.data?.findIndex(({variableHistoryItemKey}) => variableHistoryItemKey === item.variableHistoryItemKey) ??
		-1;
	const isMissing = allItems.data !== undefined && index === -1;
	const isLoadedBeforeExpansion = allItems.dataUpdatedAt < expandedAt;
	const {refetch: refetchAllItems} = allItems;
	const predecessor = index > 0 ? (allItems.data?.[index - 1] ?? null) : null;
	const current = useQuery(variableHistoryItemQuery(item.variableHistoryItemKey));
	const previous = useQuery(variableHistoryItemQuery(predecessor?.variableHistoryItemKey ?? null));
	const queries = [allItems, current, ...(predecessor === null ? [] : [previous])];
	const errors = queries.map(({error}) => error).filter((error) => error !== null);

	useEffect(() => {
		if (isMissing && isLoadedBeforeExpansion) {
			void refetchAllItems();
		}
	}, [isMissing, isLoadedBeforeExpansion, refetchAllItems]);

	const previousValue: PreviousValue | undefined =
		allItems.data === undefined || (isMissing && isLoadedBeforeExpansion)
			? undefined
			: predecessor !== null
				? previous.data === undefined
					? undefined
					: {kind: 'value', value: previous.data.value}
				: index === 0 && item.operationType === 'CREATE'
					? {kind: 'initial'}
					: {kind: 'notRecorded'};

	return {
		status:
			errors.length > 0
				? errors.some((error) => error instanceof ForbiddenError)
					? ('forbidden' as const)
					: ('error' as const)
				: current.data === undefined || previousValue === undefined
					? ('loading' as const)
					: ('ready' as const),
		newValue: current.data?.value,
		previousValue,
		retry: () => {
			queries.filter(({isError}) => isError).forEach(({refetch}) => void refetch());
		},
	};
}

export {useVariableHistoryEntry};
export type {PreviousValue};
