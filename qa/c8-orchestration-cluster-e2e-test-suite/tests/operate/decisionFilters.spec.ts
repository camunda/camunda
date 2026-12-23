/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {deploy, createSingleInstance} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {navigateToApp} from '@pages/UtilitiesPage';
import {jsonHeaders} from 'utils/http';

// Exposed at module level so tests can scope assertions to instances created by this spec.
let failedProcessInstanceKey: string;
let evaluatedProcessInstanceKey: string;

test.beforeAll(async ({request}) => {
  await deploy([
    './resources/invoiceBusinessDecisions.dmn',
    './resources/invoice.bpmn',
  ]);

  // No variables → decision evaluation error → FAILED decision instance
  const failedInstance = await createSingleInstance('invoice', 1);
  failedProcessInstanceKey = failedInstance.processInstanceKey;

  // Valid inputs → decision evaluates successfully → EVALUATED decision instance
  const evaluatedInstance = await createSingleInstance('invoice', 1, {
    amount: 500,
    invoiceCategory: 'Misc',
  });
  evaluatedProcessInstanceKey = evaluatedInstance.processInstanceKey;

  // Poll until the FAILED decision instance for OUR specific process instance is indexed.
  // Scoping by processInstanceKey prevents a false-positive from parallel tests'
  // failed instances satisfying the global FAILED filter before ours is ready.
  await expect
    .poll(
      async () => {
        const response = await request.post('/v2/decision-instances/search', {
          headers: jsonHeaders(),
          data: {
            filter: {
              state: 'FAILED',
              processInstanceKey: failedProcessInstanceKey,
            },
          },
        });
        if (response.status() !== 200) return 0;
        const result = await response.json();
        return result.page?.totalItems ?? 0;
      },
      {timeout: 60_000, intervals: [2_000, 5_000]},
    )
    .toBeGreaterThanOrEqual(1);

  // The evaluated instance must be indexed too, or unchecking Evaluated changes nothing.
  await expect
    .poll(
      async () => {
        const response = await request.post('/v2/decision-instances/search', {
          headers: jsonHeaders(),
          data: {
            filter: {
              state: 'EVALUATED',
              processInstanceKey: evaluatedProcessInstanceKey,
            },
          },
        });
        if (response.status() !== 200) return 0;
        const result = await response.json();
        return result.page?.totalItems ?? 0;
      },
      {timeout: 60_000, intervals: [2_000, 5_000]},
    )
    .toBeGreaterThanOrEqual(1);
});

test.describe('Decision Filters', () => {
  test.beforeEach(async ({page, loginPage, operateHomePage}) => {
    await navigateToApp(page, 'operate');
    await loginPage.login('demo', 'demo');
    await expect(operateHomePage.operateBanner).toBeVisible();
    await operateHomePage.clickDecisionsTab();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('Filter by decision name shows matching instances', async ({
    operateDecisionsPage,
  }) => {
    await test.step('Select decision name filter', async () => {
      await operateDecisionsPage.selectDecisionName('Invoice Classification');
    });

    await test.step('Verify filtered instances are visible', async () => {
      await expect(operateDecisionsPage.decisionInstancesList).toBeVisible();
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('row'),
      ).not.toHaveCount(0);
    });

    await test.step('Verify name filter is visibly applied', async () => {
      await expect(operateDecisionsPage.decisionNameFilter).toHaveValue(
        'Invoice Classification',
      );
    });
  });

  test('Evaluated filter shows only evaluated instances', async ({
    page,
    operateDecisionsPage,
  }) => {
    let totalCount: number;

    await test.step('Filter by decision name to scope to test instances', async () => {
      await operateDecisionsPage.selectDecisionName('Invoice Classification');
      // Wait for the decision-name filter to be committed to the URL before
      // reading counts or toggling the Failed filter. The decisions list is
      // driven entirely by the URL query params; the name selection navigates
      // asynchronously. If we uncheck Failed while that navigation is still
      // settling, the two URL updates race and the still-pending name
      // navigation overwrites the Failed change back to failed=true, so no
      // evaluated-only query is ever issued and failed instances remain in the
      // result set. Settling the name filter first makes the subsequent uncheck
      // the only in-flight navigation, so it is applied cleanly.
      await page.waitForURL(/name=invoiceClassification/);
    });

    await test.step('Get total row count with both filters active', async () => {
      await expect(operateDecisionsPage.decisionInstancesList).toBeVisible();
      // Wait for the failed instance to appear before reading the count.
      // This ensures both evaluated and failed instances are present so totalCount
      // reflects the full result set and the subsequent comparison is reliable.
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: `View process instance ${failedProcessInstanceKey}`,
        }),
      ).toBeVisible({timeout: 30_000});
      totalCount = await operateDecisionsPage.decisionInstancesList
        .getByRole('row')
        .count();
    });

    await test.step('Uncheck Failed filter', async () => {
      await operateDecisionsPage.clickFailedCheckbox();
      await expect(operateDecisionsPage.failedCheckbox).not.toBeChecked();
    });

    await test.step('Verify row count decreased (only evaluated shown)', async () => {
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('row'),
      ).not.toHaveCount(totalCount);
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: /View decision instance/,
        }),
      ).not.toHaveCount(0, {timeout: 30_000});
      const evaluatedCount = await operateDecisionsPage.decisionInstancesList
        .getByRole('row')
        .count();
      expect(evaluatedCount).toBeLessThan(totalCount);
    });

    await test.step('Verify no failed instances appear in results', async () => {
      // The failed instance's process key link must be absent — the row only appears
      // when the Failed filter is active. Using the process-instance link is more
      // reliable than getByText('Evaluation failed'), which is icon-only in the UI.
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: `View process instance ${failedProcessInstanceKey}`,
        }),
      ).toHaveCount(0);
    });
  });

  test('Failed filter shows only failed instances', async ({
    page,
    operateDecisionsPage,
  }) => {
    let totalCount: number;

    await test.step('Filter by decision name to scope to test instances', async () => {
      await operateDecisionsPage.selectDecisionName('Invoice Classification');
      await page.waitForURL(/name=invoiceClassification/);
    });

    await test.step('Get total row count with both filters active', async () => {
      await expect(operateDecisionsPage.decisionInstancesList).toBeVisible();
      // Wait until the failed instance's process-instance link is visible in the list.
      // This is more reliable than checking for 'Evaluation failed' text, which is
      // rendered as an icon (no DOM text) in the Operate UI.
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: `View process instance ${failedProcessInstanceKey}`,
        }),
      ).toBeVisible({timeout: 30_000});
      // This instance has two rows until the name filter applies, one after.
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: `View process instance ${evaluatedProcessInstanceKey}`,
        }),
      ).toHaveCount(1, {timeout: 30_000});
      totalCount = await operateDecisionsPage.decisionInstancesList
        .getByRole('row')
        .count();
    });

    await test.step('Uncheck Evaluated filter', async () => {
      // A late name navigation can still revert the click, so retry until the URL holds it.
      await expect(async () => {
        if (await operateDecisionsPage.evaluatedCheckbox.isChecked()) {
          await operateDecisionsPage.clickEvaluatedCheckbox();
        }
        await expect(page).not.toHaveURL(/evaluated=true/, {timeout: 5_000});
      }).toPass({timeout: 30_000});
      await expect(operateDecisionsPage.evaluatedCheckbox).not.toBeChecked();
    });

    await test.step('Verify row count decreased (only failed shown)', async () => {
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('row'),
      ).not.toHaveCount(totalCount);
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: /View decision instance/,
        }),
      ).not.toHaveCount(0, {timeout: 30_000});
      const failedCount = await operateDecisionsPage.decisionInstancesList
        .getByRole('row')
        .count();
      expect(failedCount).toBeLessThan(totalCount);
      await expect(
        operateDecisionsPage.decisionInstancesList.getByRole('link', {
          name: `View process instance ${evaluatedProcessInstanceKey}`,
        }),
      ).toHaveCount(0);
    });
  });
});

test.describe('Decision Filter Reset', () => {
  test.beforeEach(async ({page, loginPage, operateHomePage}) => {
    await navigateToApp(page, 'operate');
    await loginPage.login('demo', 'demo');
    await expect(operateHomePage.operateBanner).toBeVisible();
    await operateHomePage.clickDecisionsTab();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('Clicking Decisions header link resets filters to default', async ({
    operateDecisionsPage,
    operateHomePage,
  }) => {
    await test.step('Apply decision name filter', async () => {
      await operateDecisionsPage.selectDecisionName('Invoice Classification');
      await expect(operateDecisionsPage.decisionNameFilter).toHaveValue(
        'Invoice Classification',
      );
    });

    await test.step('Show an optional filter', async () => {
      await operateDecisionsPage.displayOptionalFilter(
        'Decision Instance Key(s)',
      );
      await expect(
        operateDecisionsPage.decisionInstanceKeysFilter,
      ).toBeVisible();
    });

    await test.step('Click the Decisions header link', async () => {
      await operateHomePage.decisionsTab.click();
    });

    await test.step('Verify decision name filter is cleared', async () => {
      await expect(operateDecisionsPage.decisionNameFilter).not.toHaveValue(
        'Invoice Classification',
      );
    });

    await test.step('Verify Evaluated and Failed checkboxes are both selected', async () => {
      await expect(operateDecisionsPage.evaluatedCheckbox).toBeChecked();
      await expect(operateDecisionsPage.failedCheckbox).toBeChecked();
    });

    await test.step('Verify no optional filters are visible', async () => {
      await expect(
        operateDecisionsPage.decisionInstanceKeysFilter,
      ).toBeHidden();
    });
  });
});
