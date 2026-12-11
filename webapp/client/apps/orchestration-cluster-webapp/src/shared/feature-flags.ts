/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {getSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import type {RuntimeFeature} from '#/shared/runtime-feature';

const BOOT_SEARCH_PARAMS = new URLSearchParams(window.location.search);

function getFlagSearchParam(flagName: RuntimeFeature) {
	return `enable${flagName.charAt(0).toUpperCase()}${flagName.slice(1)}`;
}

function getEnabledFlags() {
	return getSessionState('enabledFeatureFlags') ?? [];
}

function storeFlag(flagName: RuntimeFeature, isEnabled: boolean) {
	const otherFlags = getEnabledFlags().filter((name) => name !== flagName);

	storeSessionState('enabledFeatureFlags', isEnabled ? [...otherFlags, flagName] : otherFlags);
}

function isRuntimeFeatureEnabled(flagName: RuntimeFeature) {
	const searchParamValue = BOOT_SEARCH_PARAMS.get(getFlagSearchParam(flagName));

	if (searchParamValue === 'true' || searchParamValue === 'false') {
		storeFlag(flagName, searchParamValue === 'true');
	}

	return getEnabledFlags().includes(flagName);
}

function toggleRuntimeFeature(flagName: RuntimeFeature) {
	const url = new URL(window.location.href);

	storeFlag(flagName, !getEnabledFlags().includes(flagName));
	url.searchParams.delete(getFlagSearchParam(flagName));
	window.history.replaceState(window.history.state, '', url);
}

const ENABLE_PROCESS_MIGRATION = true;
const ENABLE_PROCESS_INSTANCE_MODIFICATION = true;
const ENABLE_CASE_MANAGEMENT = import.meta.env.VITE_ENABLE_CASE_MANAGEMENT === 'true';
const ENABLE_PROCESS_DEFINITION_SUSPENSION = isRuntimeFeatureEnabled('processDefinitionSuspension');
const ENABLE_VARIABLE_HISTORY = isRuntimeFeatureEnabled('variableHistory');
const ENABLE_DS_MIGRATION = isRuntimeFeatureEnabled('dsMigration');

export {
	ENABLE_DS_MIGRATION,
	ENABLE_PROCESS_MIGRATION,
	ENABLE_PROCESS_INSTANCE_MODIFICATION,
	ENABLE_CASE_MANAGEMENT,
	ENABLE_PROCESS_DEFINITION_SUSPENSION,
	ENABLE_VARIABLE_HISTORY,
	isRuntimeFeatureEnabled,
	toggleRuntimeFeature,
};
