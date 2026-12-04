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
	const {returnFocusToRef, viewStateRef} = useVariableHistoryContext();

	const openHistory = useCallback(
		(variableKey: string) => {
			viewStateRef.current = null;
			void navigate({to: '.', search: (current) => ({...current, variableHistory: variableKey})});
		},
		[navigate, viewStateRef],
	);

	const closeHistory = useCallback(
		(variableKey: string) => {
			returnFocusToRef.current = variableKey;
			viewStateRef.current = null;
			void navigate({
				to: '.',
				search: (current) => ({
					...current,
					variableHistory: undefined,
					historyElementId: undefined,
					historyElementInstanceKey: undefined,
					sort: getVariableHistorySortOrder(current.sort) === null ? current.sort : undefined,
				}),
			});
		},
		[navigate, returnFocusToRef, viewStateRef],
	);

	const filterHistory = useCallback(
		({elementId, elementInstanceKey}: {elementId: string; elementInstanceKey: string | null}) => {
			void navigate({
				to: '.',
				search: (current) => ({
					...current,
					historyElementId: elementInstanceKey === null ? elementId : undefined,
					historyElementInstanceKey: elementInstanceKey ?? undefined,
				}),
			});
		},
		[navigate],
	);

	const removeHistoryFilter = useCallback(() => {
		void navigate({
			to: '.',
			search: (current) => ({...current, historyElementId: undefined, historyElementInstanceKey: undefined}),
		});
	}, [navigate]);

	return {openHistory, closeHistory, filterHistory, removeHistoryFilter};
}

export {useVariableHistoryNavigation};
