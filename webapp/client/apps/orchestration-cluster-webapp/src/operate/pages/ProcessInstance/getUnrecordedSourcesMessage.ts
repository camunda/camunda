/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {VariableHistoryConfiguration} from '@camunda/camunda-api-zod-schemas/8.11';

const SOURCES = ['user', 'client', 'engine'] as const;

function getUnrecordedSourcesMessage(
	t: TFunction,
	language: string,
	configuration: VariableHistoryConfiguration | undefined,
): string | null {
	const missing = SOURCES.filter((source) => configuration !== undefined && !configuration[source]);

	if (missing.length === 0) {
		return null;
	}

	const sources = new Intl.ListFormat(language, {type: 'conjunction'}).format(
		missing.map((source) => t(`operate.processInstance.variableHistory.sources.${source}`)),
	);

	return t('operate.processInstance.variableHistory.unrecordedSources', {sources});
}

export {getUnrecordedSourcesMessage};
