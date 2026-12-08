/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createContext} from 'react';

type VariableHistoryContextValue = {
	expandedRows: {variableKey: string; rowKeys: string[]} | null;
	setExpandedRows: (expandedRows: {variableKey: string; rowKeys: string[]} | null) => void;
	scrollPositionRef: React.RefObject<{variableKey: string; listKey: string; scrollTop: number} | null>;
};

const VariableHistoryContext = createContext<VariableHistoryContextValue | null>(null);

export {VariableHistoryContext};
