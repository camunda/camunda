/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useLayoutEffect, useRef} from 'react';

type Options = {
	headingRef: React.RefObject<HTMLElement | null>;
	filterBySelection: () => void;
	removeFilter: () => void;
};

function useVariableHistoryFilterFocus({headingRef, filterBySelection, removeFilter}: Options) {
	const removeFilterButtonRef = useRef<HTMLButtonElement>(null);
	const filterButtonRef = useRef<HTMLButtonElement>(null);
	const pendingFocusRef = useRef<'removeFilter' | 'filterOrHeading' | null>(null);

	useLayoutEffect(() => {
		if (pendingFocusRef.current === null) {
			return;
		}
		const target =
			pendingFocusRef.current === 'removeFilter'
				? removeFilterButtonRef.current
				: (filterButtonRef.current ?? headingRef.current);
		if (target === null) {
			return;
		}
		pendingFocusRef.current = null;
		target.focus();
	});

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
