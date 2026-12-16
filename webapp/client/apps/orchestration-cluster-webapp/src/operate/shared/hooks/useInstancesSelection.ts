/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useState} from 'react';

type Mode = 'INCLUDE' | 'EXCLUDE' | 'ALL';

type SelectionState = {
	selectedIds: string[];
	mode: Mode;
};

const DEFAULT_STATE: SelectionState = {selectedIds: [], mode: 'INCLUDE'};

function useInstancesSelection(totalCount: number, hasMoreTotalItems: boolean, loadedRowIds: string[]) {
	const [state, setState] = useState<SelectionState>(DEFAULT_STATE);
	const {selectedIds, mode} = state;
	const loadedIds = new Set(loadedRowIds);
	const hasLoadedAllInstances = !hasMoreTotalItems && totalCount > 0 && loadedIds.size === totalCount;

	const getSelectionSummary = ({mode, selectedIds}: SelectionState) => {
		if (mode === 'INCLUDE') {
			return {selectedCount: selectedIds.length, isEmpty: selectedIds.length === 0};
		}
		if (mode === 'ALL') {
			return {selectedCount: totalCount, isEmpty: false};
		}

		const loadedExcludedCount = selectedIds.filter((id) => loadedIds.has(id)).length;
		const loadedSelectedCount = loadedIds.size - loadedExcludedCount;
		return {
			selectedCount: Math.max(totalCount - selectedIds.length, loadedSelectedCount),
			isEmpty: hasLoadedAllInstances && loadedSelectedCount === 0,
		};
	};

	const reset = useCallback(() => setState(DEFAULT_STATE), []);

	const selectAll = () => {
		setState((current) => (getSelectionSummary(current).isEmpty ? {selectedIds: [], mode: 'ALL'} : DEFAULT_STATE));
	};

	const select = (id: string) => {
		setState((current) => {
			let mode = current.mode;
			let selectedIds = current.selectedIds;

			if (mode === 'ALL') {
				mode = 'EXCLUDE';
			}

			if (selectedIds.includes(id)) {
				selectedIds = selectedIds.filter((selectedId) => selectedId !== id);
				if (mode === 'EXCLUDE' && selectedIds.length === 0) {
					return {selectedIds: [], mode: 'ALL'};
				}
			} else {
				selectedIds = [...selectedIds, id];
				if (
					mode === 'INCLUDE' &&
					hasLoadedAllInstances &&
					selectedIds.length === totalCount &&
					selectedIds.every((selectedId) => loadedIds.has(selectedId))
				) {
					return {selectedIds: [], mode: 'ALL'};
				}
			}

			return {selectedIds, mode};
		});
	};

	const {selectedCount, isEmpty} = getSelectionSummary(state);
	const isCountTruncated = hasMoreTotalItems && mode !== 'INCLUDE';
	const isAllSelected = mode === 'ALL' || (mode === 'EXCLUDE' && hasLoadedAllInstances && selectedCount === totalCount);
	const isIndeterminate = !isAllSelected && !isEmpty;

	const isRowSelected = useCallback(
		(id: string) => {
			switch (mode) {
				case 'INCLUDE':
					return selectedIds.includes(id);
				case 'EXCLUDE':
					return !selectedIds.includes(id);
				default:
					return true;
			}
		},
		[mode, selectedIds],
	);

	const includedIds = mode === 'INCLUDE' ? selectedIds : [];
	const excludedIds = mode === 'EXCLUDE' ? selectedIds : [];

	return {
		mode,
		selectedCount,
		isCountTruncated,
		isAllSelected,
		isIndeterminate,
		isRowSelected,
		selectAll,
		select,
		reset,
		includedIds,
		excludedIds,
	};
}

export {useInstancesSelection};
