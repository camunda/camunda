/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect} from 'vitest';
import {userEvent, type Locator} from 'vitest/browser';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';
import {runVariableHistoryMarkerTestSuite} from '#/vitest-modules/variableHistoryMarkerTestSuite';

storeSessionState('enabledFeatureFlags', ['variableHistory']);
const {ProcessInstanceVariables} = await import('./ProcessInstanceVariables');
clearSessionState('enabledFeatureFlags');

async function shouldRevealGapReasonOnHover(reason: Locator, marker: Locator) {
	await expect.element(reason).not.toBeInTheDocument();
	await userEvent.hover(marker);
	await expect.element(reason).toBeVisible();
}

runVariableHistoryMarkerTestSuite({
	path: '/operate-preview/processes/$processInstanceId/variables',
	initialEntryBase: '/operate-preview/processes',
	ProcessInstanceVariables,
	expectGapReason: shouldRevealGapReasonOnHover,
});
