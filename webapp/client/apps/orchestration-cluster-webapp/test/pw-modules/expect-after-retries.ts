/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {Locator, Page} from '@playwright/test';
import {expect} from './test-extend';

async function expectAfterRetries(page: Page, locator: Locator) {
	await expect(async () => {
		await page.clock.fastForward(5000);
		await expect(locator).toBeVisible({timeout: 250});
	}).toPass();
}

export {expectAfterRetries};
