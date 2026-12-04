/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useVariableHistoryContext} from './useVariableHistoryContext';
import {useVariableHistoryNavigation} from './useVariableHistoryNavigation';

function useVariableHistoryButton(variableKey: string) {
	const ref = useRef<HTMLButtonElement>(null);
	const {returnFocusToRef} = useVariableHistoryContext();
	const {openHistory} = useVariableHistoryNavigation();

	useEffect(() => {
		if (returnFocusToRef.current === variableKey) {
			returnFocusToRef.current = null;
			ref.current?.focus();
		}
	}, [returnFocusToRef, variableKey]);

	return {ref, onClick: () => openHistory(variableKey)};
}

export {useVariableHistoryButton};
