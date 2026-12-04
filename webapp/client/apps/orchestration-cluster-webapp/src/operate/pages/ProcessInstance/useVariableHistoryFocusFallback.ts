/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useVariableHistoryContext} from './useVariableHistoryContext';

function useVariableHistoryFocusFallback(isSettled: boolean) {
	const searchRef = useRef<HTMLInputElement>(null);
	const {returnFocusToRef} = useVariableHistoryContext();

	useEffect(() => {
		if (isSettled && returnFocusToRef.current !== null) {
			returnFocusToRef.current = null;
			searchRef.current?.focus();
		}
	}, [isSettled, returnFocusToRef]);

	return searchRef;
}

export {useVariableHistoryFocusFallback};
