/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {GetSystemConfigurationResponseBody} from '@camunda/camunda-api-zod-schemas/8.11';

const SOURCES = ['user', 'client', 'engine', 'unknown'] as const;

function getGapReason(
	t: TFunction,
	language: string,
	configuration: GetSystemConfigurationResponseBody['variableHistory'],
	resolvedLanguage?: string,
): string {
	const unrecordedSources = SOURCES.filter((source) => configuration?.[source] === false);

	if (unrecordedSources.length === 0) {
		return t('operate.processInstance.variableHistory.gapReasonNoSourceNamed');
	}

	const sources = new Intl.ListFormat(resolvedLanguage ?? language, {type: 'conjunction'}).format(
		unrecordedSources.map((source) => t(`operate.processInstance.variableHistory.sources.${source}`)),
	);

	return t('operate.processInstance.variableHistory.unrecordedSources', {sources});
}

export {getGapReason};
