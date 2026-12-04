/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback} from 'react';
import {useNavigate} from '@tanstack/react-router';
import {useVariableHistoryContext} from './useVariableHistoryContext';
import {getVariableHistorySortOrder} from './getVariableHistorySortOrder';

function useVariableHistoryNavigation() {
	const navigate = useNavigate();
	const {returnFocusToRef} = useVariableHistoryContext();

	const openHistory = useCallback(
		(variableKey: string) => {
			void navigate({to: '.', search: (current) => ({...current, variableHistory: variableKey})});
		},
		[navigate],
	);

	const closeHistory = useCallback(
		(variableKey: string) => {
			returnFocusToRef.current = variableKey;
			void navigate({
				to: '.',
				search: (current) => ({
					...current,
					variableHistory: undefined,
					sort: getVariableHistorySortOrder(current.sort) === null ? current.sort : undefined,
				}),
			});
		},
		[navigate, returnFocusToRef],
	);

	return {openHistory, closeHistory};
}

export {useVariableHistoryNavigation};
