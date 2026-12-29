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
  type Response,
} from '@playwright/test';
import {waitForAssertion} from '../utils/waitForAssertion';
import {getBatchOperationState} from '../utils/requestHelpers/batch-operation-requestHelpers';

// BatchOperationState, minus the states a cancel can still act on. A finished
// batch cannot be cancelled, so reaching one of these ends the retry loop.
const FINISHED_BATCH_STATES = /^(completed|partially_completed|failed)$/i;
// A new batch can take minutes to become visible to the cancel command, so the
// loop is bounded by elapsed time rather than a number of attempts, matching
// the lifecycle budget the batch request helpers already use.
const CANCEL_ACCEPTANCE_TIMEOUT_MS = 240_000;

export class BatchFinishedBeforeSuspendError extends Error {}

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
   * finishes first, since it can no longer be suspended; only a plain
   * Completed is the recoverable BatchFinishedBeforeSuspendError, and only if
   * no suspension call was answered 204 or went unanswered. Any answer other
   * than 204, 404 or 409 (already suspended, view still stale) throws.
   */
  async suspendUntilCommandAccepted(maxAttempts = 10): Promise<void> {
    const isSuspensionCall = (response: Response) =>
      response.request().method() === 'POST' &&
      /\/batch-operations\/[^/]+\/suspension$/.test(
        new URL(response.url()).pathname,
      );
    let suspendAccepted = false;
    let suspendOutcomeUnknown = false;

    for (let attempt = 1; attempt <= maxAttempts; attempt++) {
      const status = await this.getBatchOperationStatus();
      if (/suspended/i.test(status)) {
        return;
      }
      if (/completed|failed/i.test(status)) {
        if (suspendAccepted) {
          throw new Error(
            `Batch reached "${status}" after the suspend command was ` +
              `accepted (204); the suspension did not persist.`,
          );
        }
        if (suspendOutcomeUnknown) {
          throw new Error(
            `Batch reached "${status}" after a suspend command whose ` +
              `response was never seen; it may have been accepted.`,
          );
        }
        const message =
          `Batch reached "${status}" before the suspend command was accepted; ` +
          `a finished batch can no longer be suspended.`;
        if (/^\s*completed\s*$/i.test(status)) {
          throw new BatchFinishedBeforeSuspendError(message);
        }
        throw new Error(message);
      }

      const suspendable = await this.suspendButton
        .isEnabled()
        .catch(() => false);
      if (suspendable) {
        const [response, clicked] = await Promise.all([
          this.page
            .waitForResponse(isSuspensionCall, {timeout: 15_000})
            .catch(() => null),
          // The view polls and drops the button once the batch finishes, so a
          // failed click is left to the next status read to explain.
          this.suspendButton.click().then(
            () => true,
            () => false,
          ),
        ]);
        const responseStatus = response?.status();
        if (responseStatus === 204) {
          suspendAccepted = true;
        } else if (responseStatus === undefined) {
          suspendOutcomeUnknown ||= clicked;
        } else if (responseStatus !== 404 && responseStatus !== 409) {
          throw new Error(
            `Suspend command failed with unexpected HTTP ${responseStatus}.`,
          );
        }
      }
      await this.page.reload();
    }

    throw new Error(
      `Batch did not reach Suspended within ${maxAttempts} attempts.`,
    );
  }

  /**
   * Clicks Options > Cancel and reports whether the engine accepted it, by
   * watching the cancellation call the click fires rather than any later view
   * of the batch. 204 is acceptance; a 404 inside the eventual-consistency
   * window, or no call at all because the menu would not open, is not.
   */
  private async issueCancelAndAwaitAcceptance(
    batchOperationKey: string,
    timeout = 15_000,
  ): Promise<boolean> {
    const isCancellationCall = (response: Response) =>
      response.request().method() === 'POST' &&
      response
        .url()
        .includes(`/batch-operations/${batchOperationKey}/cancellation`);

    const [response] = await Promise.all([
      this.page
        .waitForResponse(isCancellationCall, {timeout})
        .catch(() => null),
      this.clickCancelFromOptionsMenu().catch(() => null),
    ]);

    return response?.status() === 204;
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
   * Acceptance is therefore the 204 on the cancellation call itself, not a
   * later state read: the batch endpoint serves an eventually consistent read
   * model, so an accepted command that has not been indexed yet would read as
   * a failure. The state read is kept only as a backstop, for an attempt whose
   * response was missed. The page is never reloaded here; asserting that the
   * tile converges is left to the caller, where it stays a real regression
   * guard.
   *
   * Throws if the batch finishes first, in any of its finished states, since
   * a finished batch can no longer be cancelled and retrying is pointless.
   */
  async cancelUntilCommandAccepted(
    request: APIRequestContext,
    batchOperationKey: string,
    timeoutMs = CANCEL_ACCEPTANCE_TIMEOUT_MS,
  ): Promise<void> {
    const deadline = Date.now() + timeoutMs;
    let lastState = 'unknown';

    while (Date.now() < deadline) {
      // A command accepted on an earlier pass whose response went unobserved
      // still shows up here once the read model catches up.
      lastState = await getBatchOperationState(request, batchOperationKey);
      if (/^cancell?ed$/i.test(lastState)) {
        return;
      }
      if (FINISHED_BATCH_STATES.test(lastState)) {
        throw new Error(
          `Batch reached "${lastState}" before the cancel command was ` +
            `accepted; a finished batch can no longer be cancelled.`,
        );
      }

      if (await this.issueCancelAndAwaitAcceptance(batchOperationKey)) {
        return;
      }

      await this.page.waitForTimeout(1_000);
    }

    // Backstop for a last pass whose response went unobserved: the read model
    // may have caught up with a command that was in fact accepted.
    lastState = await getBatchOperationState(request, batchOperationKey);
    if (/^cancell?ed$/i.test(lastState)) {
      return;
    }

    throw new Error(
      `Cancel command was not accepted within ${timeoutMs}ms; ` +
        `the engine still reports "${lastState}".`,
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
