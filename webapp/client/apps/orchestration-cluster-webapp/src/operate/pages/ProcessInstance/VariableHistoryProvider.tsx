/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMemo, useRef, useState} from 'react';
import {VariableHistoryContext} from './VariableHistoryContext';

type Props = {
	children: React.ReactNode;
};

const VariableHistoryProvider: React.FC<Props> = ({children}) => {
	const [expandedRows, setExpandedRows] = useState<{variableKey: string; rowKeys: string[]} | null>(null);
	const scrollPositionRef = useRef<{variableKey: string; listKey: string; scrollTop: number} | null>(null);
	const value = useMemo(() => ({expandedRows, setExpandedRows, scrollPositionRef}), [expandedRows]);

	return <VariableHistoryContext value={value}>{children}</VariableHistoryContext>;
};

export {VariableHistoryProvider};
