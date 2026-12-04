/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {useVariableHistoryContext} from './useVariableHistoryContext';

function useVariableHistoryViewState(variableKey: string, listKey: string) {
	const {viewStateRef, readViewState} = useVariableHistoryContext();
	const [initialState] = useState(
		() => readViewState(variableKey) ?? {variableKey, expandedRowKeys: [], listKey, scrollTop: 0},
	);
	const [expandedRowKeys, setExpandedRowKeys] = useState(initialState.expandedRowKeys);

	const getCurrentState = () => readViewState(variableKey) ?? initialState;

	const setRowExpanded = (rowKey: string, isExpanded: boolean) => {
		const current = getCurrentState();
		if (current.expandedRowKeys.includes(rowKey) === isExpanded) {
			return;
		}
		const nextKeys = [...current.expandedRowKeys.filter((key) => key !== rowKey), ...(isExpanded ? [rowKey] : [])];
		viewStateRef.current = {...current, expandedRowKeys: nextKeys};
		setExpandedRowKeys(nextKeys);
	};

	const saveScrollTop = (scrollTop: number) => {
		viewStateRef.current = {...getCurrentState(), listKey, scrollTop};
	};

	return {
		expandedRowKeys,
		setRowExpanded,
		initialScrollTop: initialState.listKey === listKey ? initialState.scrollTop : 0,
		saveScrollTop,
	};
}

export {useVariableHistoryViewState};
