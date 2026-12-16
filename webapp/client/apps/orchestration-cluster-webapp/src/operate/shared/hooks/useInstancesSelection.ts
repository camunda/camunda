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

function getSelectedCount(selection: SelectionState, totalCount: number, loadedRowIds: string[]) {
	if (selection.mode === 'INCLUDE') {
		return selection.selectedIds.length;
	}

	if (selection.mode === 'ALL') {
		return totalCount;
	}

	const excludedIds = new Set(selection.selectedIds);
	const uniqueLoadedSelectedCount = new Set(loadedRowIds.filter((id) => !excludedIds.has(id))).size;

	return Math.max(totalCount - selection.selectedIds.length, uniqueLoadedSelectedCount);
}

/**
 * Tri-state row-selection: select individual rows (INCLUDE), select all and then exclude a
 * few (EXCLUDE), or select every row matching the current filter, including rows not yet
 * loaded (ALL). Ported from legacy `InstancesSelection` behavior into a hook.
 */
function useInstancesSelection(totalCount: number, hasMoreTotalItems: boolean, loadedRowIds: string[]) {
	const [state, setState] = useState<SelectionState>(DEFAULT_STATE);
	const {selectedIds, mode} = state;

	const reset = useCallback(() => setState(DEFAULT_STATE), []);

	const selectAll = useCallback(() => {
		setState((current) =>
			(current.mode === 'INCLUDE' && current.selectedIds.length === 0) ||
			(current.mode === 'EXCLUDE' && getSelectedCount(current, totalCount, loadedRowIds) === 0)
				? {selectedIds: [], mode: 'ALL'}
				: {selectedIds: [], mode: 'INCLUDE'},
		);
	}, [loadedRowIds, totalCount]);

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
					if (mode === 'INCLUDE' && selectedIds.length === totalCount && totalCount !== 0 && !hasMoreTotalItems) {
						const loadedIds = new Set(loadedRowIds);
						const isExactLoadedSetSelected =
							loadedIds.size === totalCount && selectedIds.every((selectedId) => loadedIds.has(selectedId));
						if (isExactLoadedSetSelected) {
							return {selectedIds: [], mode: 'ALL'};
						}
					}
				}

				return {selectedIds, mode};
			});
		},
		[hasMoreTotalItems, loadedRowIds, totalCount],
	);

	const selectedCount = getSelectedCount(state, totalCount, loadedRowIds);
	const isCountTruncated = hasMoreTotalItems && mode !== 'INCLUDE';
	const isAllSelected =
		mode === 'ALL' || (mode === 'EXCLUDE' && !hasMoreTotalItems && totalCount > 0 && selectedCount === totalCount);
	const isIndeterminate = !isAllSelected && selectedCount > 0;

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
