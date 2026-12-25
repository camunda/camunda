/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useContext} from 'react';
import {useRouterState} from '@tanstack/react-router';
import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';
import {VariableHistoryContext} from './VariableHistoryContext';
import {useProcessInstancePage} from './useProcessInstancePage';

function useVariableHistoryContext() {
	const context = useContext(VariableHistoryContext);
	if (context === null) {
		throw new Error('VariableHistoryContext provider is required');
	}

	return context;
}

function useVariableHistoryDiagramPreview(isModificationModeEnabled: boolean) {
	const context = useContext(VariableHistoryContext);
	const {search} = useProcessInstancePage();
	const isVariablesTab = useRouterState({select: (state) => state.location.pathname.endsWith('/variables')});
	return ENABLE_VARIABLE_HISTORY && !isModificationModeEnabled && isVariablesTab && search.variableHistory !== undefined
		? context?.previewElementId
		: undefined;
}

export {useVariableHistoryContext, useVariableHistoryDiagramPreview};
