/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';

function getPreviousValueLabel(t: TFunction, previousValue: Exclude<VariableHistoryPreviousValue, {kind: 'value'}>) {
	return t(
		previousValue.kind === 'initial'
			? 'operate.processInstance.variableHistory.initialValue'
			: 'operate.processInstance.variableHistory.notRecorded',
	);
}

export {getPreviousValueLabel};
