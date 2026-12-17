/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, Locator, Page} from '@playwright/test';

/**
 * The Admin UI exists in two versions while the cutover is in progress: the
 * legacy identity client and the unified Admin. These helpers hide the
 * structural differences between them so the same test runs against both.
 */

/** Confirmations are `alertdialog` in the unified Admin and `dialog` in the legacy one. */
export function adminDialog(
  page: Page,
  name: string | RegExp,
  options?: {exact?: boolean},
): Locator {
  return page
    .getByRole('dialog', {name, ...options})
    .or(page.getByRole('alertdialog', {name, ...options}));
}

/**
 * Runs a row action: the unified Admin opens a "Row actions" menu and picks
 * the item, the legacy one has the button inline in the row.
 */
export async function clickRowAction(
  row: Locator,
  inlineButton: Locator,
  menuItem: Locator,
  timeout = 20000,
): Promise<void> {
  const rowActions = row.getByRole('button', {name: 'Row actions'});
  await expect(rowActions.or(inlineButton)).toBeVisible({timeout});
  if (await rowActions.isVisible()) {
    await rowActions.click({timeout});
    await menuItem.click({timeout});
  } else {
    await inlineButton.click({timeout});
  }
}

export const escapeRegExp = (value: string) =>
  value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/**
 * The login page URL after the session ended on `path`. The legacy Admin
 * keeps the page in `next`, the unified one in `redirect`.
 */
export function adminLoginUrl(loginPath: string, path: string): RegExp {
  return new RegExp(
    `${escapeRegExp(loginPath)}\\?(next=${escapeRegExp(path)}|redirect=${escapeRegExp(encodeURIComponent(path))})$`,
  );
}

/** The legacy identity client loads `config.js`, the unified Admin does not. */
export async function isLegacyAdmin(page: Page): Promise<boolean> {
  return (await page.locator('script[src$="config.js"]').count()) > 0;
}
