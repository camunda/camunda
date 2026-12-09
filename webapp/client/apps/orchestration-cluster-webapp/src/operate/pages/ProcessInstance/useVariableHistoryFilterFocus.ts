/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';

type Options = {
	filterLabel: string | null;
	headingRef: React.RefObject<HTMLElement | null>;
	filterBySelection: () => void;
	removeFilter: () => void;
};

function useVariableHistoryFilterFocus({filterLabel, headingRef, filterBySelection, removeFilter}: Options) {
	const removeFilterButtonRef = useRef<HTMLButtonElement>(null);
	const filterButtonRef = useRef<HTMLButtonElement>(null);
	const pendingFocusRef = useRef<'removeFilter' | 'filterOrHeading' | null>(null);

	useEffect(() => {
		const target =
			pendingFocusRef.current === 'removeFilter' && filterLabel !== null
				? removeFilterButtonRef.current
				: pendingFocusRef.current === 'filterOrHeading' && filterLabel === null
					? (filterButtonRef.current ?? headingRef.current)
					: null;
		if (target === null) {
			return;
		}
		pendingFocusRef.current = null;
		target.focus();
	}, [filterLabel, headingRef]);

	return {
		removeFilterButtonRef,
		filterButtonRef,
		filterBySelection: () => {
			pendingFocusRef.current = 'removeFilter';
			filterBySelection();
		},
		removeFilter: () => {
			pendingFocusRef.current = 'filterOrHeading';
			removeFilter();
		},
	};
}

export {useVariableHistoryFilterFocus};
