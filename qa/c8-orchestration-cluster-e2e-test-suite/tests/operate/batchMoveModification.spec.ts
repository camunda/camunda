/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {randomUUID} from 'crypto';
import {test} from '@fixtures';
import {expect} from '@playwright/test';
import {
  deployWithSubstitutions,
  createInstances,
  waitForProcessInstancesIndexed,
} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {
  navigateToAppHome,
  hideHelperModals,
  gotoProcessesPage,
} from '@pages/UtilitiesPage';
import {waitForAssertion} from 'utils/waitForAssertion';

const NUM_PROCESS_INSTANCES = 10;
const NUM_SELECTED_PROCESS_INSTANCES = 4;

// Unique per run (and per retry — Playwright reloads the file in a fresh worker)
// so leftover instances from a prior attempt never inflate the exact-count
// assertions below.
const processId = `orderProcessBatchMod-${randomUUID().slice(0, 8)}`;

test.beforeAll(async () => {
  await deployWithSubstitutions('./resources/orderProcessBatchMod_v_1.bpmn', {
    orderProcessBatchMod: processId,
  });

  const instances = await createInstances(processId, 1, NUM_PROCESS_INSTANCES);

  await waitForProcessInstancesIndexed(
    instances.map((instance) => instance.processInstanceKey),
  );
});

test.describe('Process Instance Batch Modification', () => {
  test.beforeEach(async ({page, operateHomePage}) => {
    await navigateToAppHome(page, 'operate');
    await expect(operateHomePage.operateBanner).toBeVisible();
    await hideHelperModals(page);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('Move Operation', async ({
    page,
    operateProcessesPage,
    operateDiagramPage,
    operateProcessModificationModePage,
  }) => {
    await test.step('Navigate to processes page with filters', async () => {
      await gotoProcessesPage(page, {
        searchParams: {
          active: 'true',
          processDefinitionId: processId,
          processDefinitionVersion: '1',
          elementId: 'checkPayment',
        },
      });
    });

    await test.step('Verify correct number of instances displayed', async () => {
      await expect(
        page.getByText(`${NUM_PROCESS_INSTANCES} results`),
      ).toBeVisible();
    });

    await test.step('Select 4 process instances for move modification', async () => {
      await operateProcessesPage.selectProcessInstances(
        NUM_SELECTED_PROCESS_INSTANCES,
      );
    });

    await test.step('Start move modification', async () => {
      await operateProcessModificationModePage.startBatchMoveModification();
    });

    await test.step('Select target flow node', async () => {
      await operateDiagramPage.clickFlowNode('shipArticles');

      await operateProcessModificationModePage.expectModificationNotification(
        NUM_SELECTED_PROCESS_INSTANCES,
        'Check payment',
        'Ship Articles',
      );
    });

    await test.step('Test undo functionality', async () => {
      await operateProcessModificationModePage.clickUndoButton();

      await expect(
        operateProcessModificationModePage.modificationNotification.filter({
          hasText: 'Modification scheduled',
        }),
      ).toBeHidden();

      await expect(
        operateProcessModificationModePage.batchModificationModeText,
      ).toBeVisible();
      await expect(
        operateProcessModificationModePage.reviewModificationButton,
      ).toBeDisabled();
    });

    await test.step('Re-select target flow node and apply modification', async () => {
      await operateDiagramPage.clickFlowNode('shipArticles');

      await operateProcessModificationModePage.expectModificationNotification(
        NUM_SELECTED_PROCESS_INSTANCES,
        'Check payment',
        'Ship Articles',
      );

      await operateProcessModificationModePage.reviewAndConfirmModification();
    });

    await test.step('Filter and verify modified instances', async () => {
      await waitForAssertion({
        assertion: async () => {
          await operateDiagramPage.clickFlowNode('shipArticles');
          await expect(
            page.getByText(`${NUM_SELECTED_PROCESS_INSTANCES} results`),
          ).toBeVisible({
            timeout: 30000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });
    });

    await test.step('Wait for modification to complete and verify flow nodes', async () => {
      await operateDiagramPage.clickFlowNode('shipArticles');
      await expect(
        await operateDiagramPage.getStateOverlayLocatorByElementNameAndState(
          'checkPayment',
          'canceled',
        ),
      ).toHaveText(NUM_SELECTED_PROCESS_INSTANCES.toString());

      await expect(
        await operateDiagramPage.getStateOverlayLocatorByElementNameAndState(
          'shipArticles',
          'active',
        ),
      ).toHaveText(NUM_SELECTED_PROCESS_INSTANCES.toString());
    });
  });

  test('Exit Modal', async ({
    page,
    operateProcessesPage,
    operateDiagramPage,
    operateProcessModificationModePage,
    operateHomePage,
    operateDashboardPage,
  }) => {
    await test.step('Navigate to processes page and select instance', async () => {
      await gotoProcessesPage(page, {
        searchParams: {
          active: 'true',
          processDefinitionId: processId,
          processDefinitionVersion: '1',
          elementId: 'checkPayment',
        },
      });
      await operateProcessesPage.selectProcessInstances(1);
    });

    await test.step('Enter batch modification mode', async () => {
      await operateProcessModificationModePage.startBatchMoveModification();

      await operateDiagramPage.clickFlowNode('shipArticles');
    });

    await test.step('Test navigation interruption and modal', async () => {
      await operateHomePage.clickDashboardLink();

      await expect(
        operateProcessModificationModePage.exitModificationModeModal.dialog,
      ).toBeVisible();
      await expect(
        operateProcessModificationModePage.exitModificationModeModal.subtitle,
      ).toBeVisible();
    });

    await test.step('Test modal cancellation', async () => {
      await operateProcessModificationModePage.cancelExitModificationMode();
      await expect(
        operateProcessModificationModePage.exitModificationModeModal.dialog,
      ).toBeHidden();
      await expect(
        operateProcessModificationModePage.batchModificationModeText,
      ).toBeVisible();
    });

    await test.step('Test modal confirmation and exit', async () => {
      await operateHomePage.clickDashboardLink();

      await operateProcessModificationModePage.confirmExitModificationMode();

      await expect(
        operateProcessModificationModePage.batchModificationModeText,
      ).toBeHidden();

      await expect(operateDashboardPage.runningInstancesText).toBeVisible();

      await page.goBack();

      await expect(
        operateProcessModificationModePage.batchModificationModeText,
      ).toBeHidden();
    });
  });
});
