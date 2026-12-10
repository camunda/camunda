/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createContext} from 'react';
import type {ProcessInstanceSelection} from './processInstanceSearch';

type VariableListScope = {
	scopeKey: string | null;
	isPlaceholder: boolean;
	hasNoContent: boolean;
	hasMultipleInstances: boolean;
	canQuery: boolean;
};

type VariableHistoryOrigin = {
	variableKey: string;
	selection: ProcessInstanceSelection;
	scope: VariableListScope;
};

type VariableHistoryContextValue = {
	returnFocusToRef: React.RefObject<string | null>;
	origin: VariableHistoryOrigin | null;
	setOrigin: (origin: VariableHistoryOrigin | null) => void;
	previewElementId: string | null;
	setPreviewHover: (ownerId: string, elementId: string | null) => void;
	setPreviewFocus: (ownerId: string, elementId: string | null) => void;
	clearPreview: () => void;
	expandedRows: {variableKey: string; rowKeys: string[]} | null;
	setExpandedRows: (expandedRows: {variableKey: string; rowKeys: string[]} | null) => void;
	scrollPositionRef: React.RefObject<{variableKey: string; listKey: string; scrollTop: number} | null>;
};

const VariableHistoryContext = createContext<VariableHistoryContextValue | null>(null);

export {VariableHistoryContext};
export type {VariableHistoryOrigin};
