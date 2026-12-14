/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useLayoutEffect, useRef} from 'react';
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
	const pendingRestoreScrollTopRef = useRef<number | null>(null);
	const lastProgrammaticScrollTopRef = useRef<number | null>(null);
	const tableResizeObserverRef = useRef<ResizeObserver | null>(null);

	const clearRestoreState = () => {
		pendingRestoreScrollTopRef.current = null;
		lastProgrammaticScrollTopRef.current = null;
		tableResizeObserverRef.current?.disconnect();
		tableResizeObserverRef.current = null;
	};

	useLayoutEffect(() => {
		const scrollPosition = scrollPositionRef.current;
		const scrollContainer = scrollContainerRef.current;
		if (scrollContainer === null || scrollPosition?.variableKey !== variableKey || scrollPosition.listKey !== listKey) {
			clearRestoreState();
			return;
		}

		pendingRestoreScrollTopRef.current = scrollPosition.scrollTop;
		const restoreScrollPosition = () => {
			const targetScrollTop = pendingRestoreScrollTopRef.current;
			if (scrollContainerRef.current === null || targetScrollTop === null) {
				return;
			}

			const maxScrollTop = Math.max(
				0,
				scrollContainerRef.current.scrollHeight - scrollContainerRef.current.clientHeight,
			);
			const nextScrollTop = Math.min(targetScrollTop, maxScrollTop);
			lastProgrammaticScrollTopRef.current = nextScrollTop;
			scrollContainerRef.current.scrollTo({top: nextScrollTop});

			if (Math.abs(nextScrollTop - targetScrollTop) <= 1) {
				clearRestoreState();
				return;
			}

			scrollPositionRef.current = {variableKey, listKey, scrollTop: targetScrollTop};
		};

		restoreScrollPosition();
		if (pendingRestoreScrollTopRef.current === null) {
			return;
		}

		const table = scrollContainer.querySelector('table');
		if (table === null) {
			return;
		}

		const observer = new ResizeObserver(restoreScrollPosition);
		observer.observe(table);
		tableResizeObserverRef.current = observer;
		return () => {
			observer.disconnect();
		};
	}, [scrollPositionRef, scrollContainerRef, variableKey, listKey]);

	return {
		expandedRowKeys,
		setRowExpanded: (rowKey: string, isExpanded: boolean) =>
			setExpandedRows({
				variableKey,
				rowKeys: [...expandedRowKeys.filter((key) => key !== rowKey), ...(isExpanded ? [rowKey] : [])],
			}),
		saveScrollTop: (scrollTop: number) => {
			const pendingRestoreScrollTop = pendingRestoreScrollTopRef.current;
			if (pendingRestoreScrollTop !== null) {
				const lastProgrammaticScrollTop = lastProgrammaticScrollTopRef.current;
				if (lastProgrammaticScrollTop !== null && Math.abs(lastProgrammaticScrollTop - scrollTop) <= 1) {
					scrollPositionRef.current = {variableKey, listKey, scrollTop: pendingRestoreScrollTop};
					return;
				}

				clearRestoreState();
			}
			scrollPositionRef.current = {variableKey, listKey, scrollTop};
		},
	};
}

export {useVariableHistoryViewState};
