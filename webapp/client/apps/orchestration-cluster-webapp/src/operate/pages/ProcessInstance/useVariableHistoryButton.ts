/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useNavigate} from '@tanstack/react-router';
import {useVariableHistoryContext} from './useVariableHistoryContext';

function useVariableHistoryButton(variableKey: string) {
	const ref = useRef<HTMLButtonElement>(null);
	const navigate = useNavigate();
	const {returnFocusToRef} = useVariableHistoryContext();

	useEffect(() => {
		if (returnFocusToRef.current === variableKey) {
			returnFocusToRef.current = null;
			ref.current?.focus();
		}
	}, [returnFocusToRef, variableKey]);

	return {
		ref,
		onClick: () => void navigate({to: '.', search: (current) => ({...current, variableHistory: variableKey})}),
	};
}

export {useVariableHistoryButton};
