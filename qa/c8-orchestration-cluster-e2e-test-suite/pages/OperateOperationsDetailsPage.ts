/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {
  expect,
  type APIRequestContext,
  type Locator,
  type Page,
} from '@playwright/test';
import {waitForAssertion} from '../utils/waitForAssertion';
import {getBatchOperationState} from '../utils/requestHelpers/batch-operation-requestHelpers';

export class OperateOperationsDetailsPage {
  private page: Page;
  private tileElement: Locator;
  readonly state: Locator;
  readonly summaryOfItems: Locator;
  readonly forbiddenMessage: Locator;
  readonly backButton: Locator;
  readonly suspendButton: Locator;
  readonly resumeButton: Locator;
  readonly optionsMenuButton: Locator;
  readonly itemsTable: Locator;
  readonly itemsTableRows: Locator;
  readonly stateBadge: Locator;
  readonly summaryTile: Locator;
  readonly actorTile: Locator;
  readonly startDateTile: Locator;

  constructor(page: Page) {
    this.page = page;
    this.tileElement = this.page.locator('.cds--tile');
    this.state = this.tileElement
      .filter({hasText: 'State'})
      .getByRole('status', {name: /Batch operation status:/});
    this.summaryOfItems = this.tileElement
      .filter({hasText: 'Summary of items'})
      .getByRole('status');
    this.summaryTile = this.tileElement.filter({hasText: 'Summary of items'});
    this.actorTile = this.tileElement.filter({hasText: 'Actor'});
    this.startDateTile = this.tileElement.filter({hasText: 'Start date'});
    this.forbiddenMessage = page.getByText(/403 - You do not have permission/);
    this.backButton = page.getByRole('button', {
      name: 'Back to batch operations',
    });
    this.suspendButton = page.getByRole('button', {name: /^Suspend$/i});
    this.resumeButton = page.getByRole('button', {name: /^Resume$/i});
    this.optionsMenuButton = page.getByRole('button', {name: /More actions/i});
    this.itemsTable = page.getByRole('table');
    this.itemsTableRows = this.itemsTable.getByRole('row');
    this.stateBadge = this.state;
  }

  async goto(batchOperationKey: string): Promise<void> {
    await this.page.goto(
      `${process.env.CORE_APPLICATION_URL}/operate/batch-operations/${batchOperationKey}`,
    );
  }

  async clickCancelFromOptionsMenu(): Promise<void> {
    await this.optionsMenuButton.click();
    await this.page.getByRole('menuitem', {name: /^Cancel\b/i}).click();
  }

  // Reloads between attempts: the detail view does not refresh itself (#52021).
  async expectState(state: string | RegExp): Promise<void> {
    await waitForAssertion({
      assertion: async () => {
        await expect(this.state).toHaveText(state, {timeout: 15_000});
      },
      onFailure: async () => {
        await this.page.reload();
      },
    });
  }

  async getBatchOperationStatus(): Promise<string> {
    return await this.state.innerText();
  }

  /**
   * Re-clicks Suspend until the state flips to Suspended. The button enables
   * before the new batch is visible to the command (404, not retried by the UI),
   * and the view needs a reload to refresh (#52021). Throws if the batch
   * finishes first, since it can no longer be suspended.
   */
  async suspendUntilCommandAccepted(maxAttempts = 10): Promise<void> {
    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      const status = await this.getBatchOperationStatus();
      if (/suspended/i.test(status)) {
        return;
      }
      if (/completed|failed/i.test(status)) {
        throw new Error(
          `Batch reached "${status}" before the suspend command was accepted; ` +
            `a finished batch can no longer be suspended.`,
        );
      }

      const suspendable = await this.suspendButton
        .isEnabled()
        .catch(() => false);
      if (suspendable) {
        await this.suspendButton.click();
      }
      await this.page.reload();
    }

    throw new Error(
      `Batch did not reach Suspended within ${maxAttempts} attempts.`,
    );
  }

  /**
   * Re-issues Options > Cancel until the engine accepts the command, and stops
   * there, leaving the page exactly as the accepted click left it.
   *
   * Two separate things used to be conflated here. One is that the command can
   * be refused: the options menu is driven by the read model, so Cancel is
   * clickable before the freshly created batch is visible to the cancel
   * command, and that click 404s without the UI retrying it. The other is
   * whether the detail view then shows the new state by itself, which is
   * precisely what #52021 covers. Deciding acceptance from the page, and
   * reloading to get a fresh answer, collapsed the second question into the
   * first and would have let these tests pass against a view that never
   * updates on its own.
   *
   * So acceptance is read from the engine and the page is never reloaded here.
   * Asserting that the tile converges is left to the caller, where it stays a
   * real regression guard.
   *
   * Throws if the batch finishes first, since a Completed/Failed batch can no
   * longer be cancelled and further attempts would be pointless.
   */
  async cancelUntilCommandAccepted(
    request: APIRequestContext,
    batchOperationKey: string,
    maxAttempts = 10,
  ): Promise<void> {
    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      const state = await getBatchOperationState(request, batchOperationKey);
      if (/^cancell?ed$/i.test(state)) {
        return;
      }
      if (/^(completed|failed)$/i.test(state)) {
        throw new Error(
          `Batch reached "${state}" before the cancel command was accepted; ` +
            `a finished batch can no longer be cancelled.`,
        );
      }

      // A click that lands before the batch is visible to the command fails in
      // the UI; swallow it so the next attempt can re-issue the command.
      await this.clickCancelFromOptionsMenu().catch(() => {});
      await this.page.waitForTimeout(1_000);
    }

    // The command can be accepted on the final attempt, so read the engine once
    // more before calling it a failure.
    const finalState = await getBatchOperationState(request, batchOperationKey);
    if (/^cancell?ed$/i.test(finalState)) {
      return;
    }

    throw new Error(
      `Cancel command was not accepted within ${maxAttempts} attempts; ` +
        `the engine still reports "${finalState}".`,
    );
  }

  async getBatchOperationKey(): Promise<string> {
    const url = this.page.url();

    const match = url.match(/\/batch-operations\/([^/?]+)/);
    if (match && match[1]) {
      const batchOperationKey = match[1];
      return batchOperationKey;
    }

    throw new Error(`Could not extract batch operation ID from URL: ${url}`);
  }

  getProcessInstanceLink(processInstanceKey: string): Locator {
    return this.page.getByRole('link', {
      name: `View process instance ${processInstanceKey}`,
    });
  }
}
