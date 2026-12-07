/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {getSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';

const BOOT_SEARCH_PARAMS = new URLSearchParams(window.location.search);

function getFlagSearchParam(flagName: string) {
	return `enable${flagName.charAt(0).toUpperCase()}${flagName.slice(1)}`;
}

function getEnabledFlags() {
	return getSessionState('enabledFeatureFlags') ?? [];
}

function storeFlag(flagName: string, isEnabled: boolean) {
	const otherFlags = getEnabledFlags().filter((name) => name !== flagName);

	storeSessionState('enabledFeatureFlags', isEnabled ? [...otherFlags, flagName] : otherFlags);
}

function isRuntimeFeatureEnabled(flagName: string) {
	const searchParamValue = BOOT_SEARCH_PARAMS.get(getFlagSearchParam(flagName));

	if (searchParamValue === 'true' || searchParamValue === 'false') {
		storeFlag(flagName, searchParamValue === 'true');
	}

	return getEnabledFlags().includes(flagName);
}

function toggleRuntimeFeature(flagName: string) {
	const url = new URL(window.location.href);

	storeFlag(flagName, !getEnabledFlags().includes(flagName));
	url.searchParams.delete(getFlagSearchParam(flagName));
	window.history.replaceState(window.history.state, '', url);
}

const ENABLE_PROCESS_MIGRATION = true;
const ENABLE_PROCESS_INSTANCE_MODIFICATION = true;
const ENABLE_CASE_MANAGEMENT = import.meta.env.VITE_ENABLE_CASE_MANAGEMENT === 'true';

export {
	ENABLE_PROCESS_MIGRATION,
	ENABLE_PROCESS_INSTANCE_MODIFICATION,
	ENABLE_CASE_MANAGEMENT,
	isRuntimeFeatureEnabled,
	toggleRuntimeFeature,
};
