/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useLayoutEffect} from 'react';
import {useVariableHistoryContext} from './useVariableHistoryContext';

function useVariableHistoryViewState({
	variableKey,
	listKey,
	scrollContainerRef,
}: {
	variableKey: string;
	listKey: string;
	scrollContainerRef: React.RefObject<HTMLElement | null>;
}) {
	const {expandedRows, setExpandedRows, scrollPositionRef} = useVariableHistoryContext();
	const expandedRowKeys = expandedRows?.variableKey === variableKey ? expandedRows.rowKeys : [];

	useLayoutEffect(() => {
		const scrollPosition = scrollPositionRef.current;
		if (scrollPosition?.variableKey === variableKey && scrollPosition.listKey === listKey) {
			scrollContainerRef.current?.scrollTo({top: scrollPosition.scrollTop});
		}
	}, [scrollPositionRef, scrollContainerRef, variableKey, listKey]);

	return {
		expandedRowKeys,
		setRowExpanded: (rowKey: string, isExpanded: boolean) =>
			setExpandedRows({
				variableKey,
				rowKeys: [...expandedRowKeys.filter((key) => key !== rowKey), ...(isExpanded ? [rowKey] : [])],
			}),
		saveScrollTop: (scrollTop: number) => {
			scrollPositionRef.current = {variableKey, listKey, scrollTop};
		},
	};
}

export {useVariableHistoryViewState};
