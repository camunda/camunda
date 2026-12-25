/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';
import {useProcessInstanceModification} from './useProcessInstanceModification';
import {useProcessInstancePage} from './useProcessInstancePage';
import {useVariableHistoryContext} from './useVariableHistoryContext';
import {useVariableScope} from './useVariableScope';

function useVariableListScope() {
	const scope = useVariableScope();
	const {search} = useProcessInstancePage();
	const {isModificationModeEnabled} = useProcessInstanceModification();
	const {origin} = useVariableHistoryContext();
	const isHistoryOpen = ENABLE_VARIABLE_HISTORY && !isModificationModeEnabled && search.variableHistory !== undefined;
	const isOriginScopeActive = origin !== null && isHistoryOpen && origin.variableKey === search.variableHistory;

	return {
		...(isOriginScopeActive ? origin.scope : scope),
		ignoreElementSelectionError: isOriginScopeActive,
	};
}

export {useVariableListScope};
