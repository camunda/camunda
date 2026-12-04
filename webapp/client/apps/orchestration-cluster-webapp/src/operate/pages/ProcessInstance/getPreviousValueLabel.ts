/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {PreviousValue} from './useVariableHistoryEntry';

function getPreviousValueLabel(t: TFunction, previousValue: PreviousValue) {
	switch (previousValue.kind) {
		case 'initial':
			return t('operate.processInstance.variableHistory.initialValue');
		case 'notRecorded':
			return t('operate.processInstance.variableHistory.notRecorded');
		default:
			return t('operate.processInstance.variableHistory.valueUnavailable');
	}
}

export {getPreviousValueLabel};
