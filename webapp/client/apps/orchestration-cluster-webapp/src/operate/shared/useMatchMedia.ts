/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useMemo, useSyncExternalStore} from 'react';

const BREAKPOINTS = {
	sm: {width: '20rem'},
	md: {width: '42rem'},
	lg: {width: '66rem'},
	xlg: {width: '82rem'},
	max: {width: '99rem'},
} as const;

function useMatchMedia(mediaQuery: string): boolean {
	const query = useMemo(() => window.matchMedia(mediaQuery), [mediaQuery]);
	const subscribe = useCallback(
		(listener: () => void) => {
			query.addEventListener('change', listener);
			return () => query.removeEventListener('change', listener);
		},
		[query],
	);

	return useSyncExternalStore(subscribe, () => query.matches);
}

function isWidthBelowBreakpoint(name: keyof typeof BREAKPOINTS): string {
	return `(max-width: ${BREAKPOINTS[name].width})`;
}

function isWidthAboveBreakpoint(name: keyof typeof BREAKPOINTS): string {
	return `(min-width: ${BREAKPOINTS[name].width})`;
}

export {useMatchMedia, isWidthBelowBreakpoint, isWidthAboveBreakpoint};
