/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMemo, useRef, useState} from 'react';
import {VariableHistoryContext} from './useVariableHistoryContext';

type Props = {
	isEnabled: boolean;
	children: React.ReactNode;
};

const VariableHistoryProvider: React.FC<Props> = ({isEnabled, children}) => {
	const [previewElementId, setPreviewElementId] = useState<string | null>(null);
	const returnFocusToRef = useRef<string | null>(null);
	const value = useMemo(
		() => ({isEnabled, previewElementId, setPreviewElementId, returnFocusToRef}),
		[isEnabled, previewElementId],
	);

	return <VariableHistoryContext value={value}>{children}</VariableHistoryContext>;
};

export {VariableHistoryProvider};
