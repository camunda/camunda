/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useNavigate} from '@tanstack/react-router';

function useVariableHistoryButton(variableKey: string) {
	const navigate = useNavigate();

	return {
		'data-history-key': variableKey,
		onClick: () => void navigate({to: '.', search: (current) => ({...current, variableHistory: variableKey})}),
	};
}

export {useVariableHistoryButton};
