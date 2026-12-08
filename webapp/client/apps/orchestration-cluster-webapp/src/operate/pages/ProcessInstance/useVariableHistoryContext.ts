/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useContext} from 'react';
import {VariableHistoryContext} from './VariableHistoryContext';

function useVariableHistoryContext() {
	const context = useContext(VariableHistoryContext);
	if (context === null) {
		throw new Error('VariableHistoryContext provider is required');
	}

	return context;
}

export {useVariableHistoryContext};
