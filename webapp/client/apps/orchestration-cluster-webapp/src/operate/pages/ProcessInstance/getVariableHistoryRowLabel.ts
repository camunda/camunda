/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';

function getVariableHistoryRowLabel(
	item: VariableHistoryItem,
	isExpanded: boolean,
	{t, getElementName}: {t: TFunction; getElementName: (elementId: string) => string},
) {
	return t(
		isExpanded
			? 'operate.processInstance.variableHistory.collapseRowOf'
			: 'operate.processInstance.variableHistory.expandRowOf',
		{actor: getVariableHistoryActor(item, {t, getElementName}).name, time: formatTimestamp(item.timestamp)},
	);
}

export {getVariableHistoryRowLabel};
