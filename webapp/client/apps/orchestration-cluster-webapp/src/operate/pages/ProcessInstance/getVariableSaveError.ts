/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import {VariableNumberError} from '#/operate/shared/Editors/variableJSON';
import {requestErrorSchema} from '#/shared/http/request';
import {VariableSaveUnconfirmedError} from './saveVariable';

type VariableSaveError = {value: string} | {kind: 'warning' | 'error'; title: string; subtitle?: string};

function getVariableSaveError(error: unknown, t: TFunction): VariableSaveError {
	if (error instanceof VariableNumberError) {
		return {
			value: t(
				error.reason === 'browser'
					? 'operate.processInstance.variables.validation.browserPrecision'
					: 'operate.processInstance.variables.validation.decimalPrecision',
			),
		};
	}
	if (error instanceof VariableSaveUnconfirmedError) {
		return {kind: 'warning', title: t('operate.processInstance.variables.saveUnconfirmed')};
	}

	const response = requestErrorSchema.safeParse(error).data?.response;
	if (response?.status === 403) {
		return {
			kind: 'warning',
			title: t('operate.shared.operations.forbiddenTitle'),
			subtitle: t('operate.shared.operations.forbiddenSubtitle'),
		};
	}
	return {kind: 'error', title: t('operate.processInstance.variables.saveFailed'), subtitle: response?.statusText};
}

export {getVariableSaveError};
