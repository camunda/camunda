/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';

function getSingleValueLabels(t: TFunction, previousValue: Exclude<VariableHistoryPreviousValue, {kind: 'value'}>) {
	return previousValue.kind === 'initial'
		? {
				label: t('operate.processInstance.variableHistory.initialValue'),
				copyLabel: t('operate.processInstance.variableHistory.copyInitialValue'),
				note: null,
			}
		: {
				label: t('operate.processInstance.variableHistory.newValue'),
				copyLabel: t('operate.processInstance.variableHistory.copyNewValue'),
				note: t('operate.processInstance.variableHistory.previousValueNotRecorded'),
			};
}

export {getSingleValueLabels};
