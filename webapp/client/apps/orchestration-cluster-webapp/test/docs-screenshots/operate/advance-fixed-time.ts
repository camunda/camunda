/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {Page} from '@playwright/test';

async function advanceFixedTime(page: Page, milliseconds: number) {
	const now = await page.evaluate(() => Date.now());
	await page.clock.setFixedTime(now + milliseconds);
}

export {advanceFixedTime};
