/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useMemo, useState} from 'react';

type Mode = 'INCLUDE' | 'EXCLUDE' | 'ALL';

type SelectionState = {
	selectedIds: string[];
	mode: Mode;
};

const DEFAULT_STATE: SelectionState = {selectedIds: [], mode: 'INCLUDE'};

/**
 * Tri-state row-selection: select individual rows (INCLUDE), select all and then exclude a
 * few (EXCLUDE), or select every row matching the current filter, including rows not yet
 * loaded (ALL). Ported from legacy `InstancesSelection` behavior into a hook.
 */
function useInstancesSelection(totalCount: number, hasMoreTotalItems: boolean, loadedRowIds: string[]) {
	const [state, setState] = useState<SelectionState>(DEFAULT_STATE);
	const {selectedIds, mode} = state;
	const loadedIds = useMemo(() => new Set(loadedRowIds), [loadedRowIds]);
	const hasLoadedAllInstances = !hasMoreTotalItems && totalCount > 0 && loadedIds.size === totalCount;

	const getSelectionSummary = useCallback(
		({mode, selectedIds}: SelectionState) => {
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
		},
		[hasLoadedAllInstances, loadedIds, totalCount],
	);

	const reset = useCallback(() => setState(DEFAULT_STATE), []);

	const selectAll = useCallback(() => {
		setState((current) => (getSelectionSummary(current).isEmpty ? {selectedIds: [], mode: 'ALL'} : DEFAULT_STATE));
	}, [getSelectionSummary]);

	// Normalizing to ALL happens inline here (rather than in a reactive effect keyed on
	// selectedIds/mode) once the exact loaded result set is fully selected or EXCLUDE reaches zero.
	const select = useCallback(
		(id: string) => {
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
		},
		[hasLoadedAllInstances, loadedIds, totalCount],
	);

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
