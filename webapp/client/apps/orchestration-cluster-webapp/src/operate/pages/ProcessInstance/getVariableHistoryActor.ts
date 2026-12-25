/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';

type VariableHistoryActor = {
	typeLabel: string;
	name: string;
};

function getVariableHistoryActor(
	{actorType, actorId, agentElementId}: Pick<VariableHistoryItem, 'actorType' | 'actorId' | 'agentElementId'>,
	{t, getElementName}: {t: TFunction; getElementName: (elementId: string) => string},
): VariableHistoryActor {
	const unknown = t('operate.processInstance.variableHistory.actorTypes.UNKNOWN');

	switch (actorType) {
		case 'USER':
			return {typeLabel: t('operate.processInstance.variableHistory.actorTypes.USER'), name: actorId ?? unknown};
		case 'CLIENT':
			return agentElementId === null
				? {
						typeLabel: t('operate.processInstance.variableHistory.actorTypeDescriptions.CLIENT'),
						name: actorId ?? unknown,
					}
				: {
						typeLabel: t('operate.processInstance.variableHistory.agentActor', {client: actorId ?? unknown}),
						name: getElementName(agentElementId),
					};
		case 'ENGINE':
			return {
				typeLabel: t('operate.processInstance.variableHistory.actorTypeDescriptions.ENGINE'),
				name: t('operate.processInstance.variableHistory.actorTypeDescriptions.ENGINE'),
			};
		case 'UNKNOWN':
			return {typeLabel: unknown, name: unknown};
		default:
			return {typeLabel: actorType, name: actorId ?? actorType};
	}
}

export {getVariableHistoryActor};
