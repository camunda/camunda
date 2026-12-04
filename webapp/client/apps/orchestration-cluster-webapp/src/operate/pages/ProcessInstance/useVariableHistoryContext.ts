/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createContext, useContext} from 'react';

type VariableHistoryViewState = {variableKey: string; expandedRowKeys: string[]; listKey: string; scrollTop: number};

type VariableHistoryContextValue = {
	isEnabled: boolean;
	previewElementId: string | null;
	setPreviewElementId: (elementId: string | null) => void;
	returnFocusToRef: React.RefObject<string | null>;
	viewStateRef: React.RefObject<VariableHistoryViewState | null>;
	readViewState: (variableKey: string) => VariableHistoryViewState | null;
};

const VariableHistoryContext = createContext<VariableHistoryContextValue | null>(null);

function useVariableHistoryContext() {
	const context = useContext(VariableHistoryContext);
	if (context === null) {
		throw new Error('VariableHistoryContext provider is required');
	}

	return context;
}

export {VariableHistoryContext, useVariableHistoryContext};
