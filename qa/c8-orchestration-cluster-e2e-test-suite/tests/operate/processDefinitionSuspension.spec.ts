/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {navigateToAppHome} from '@pages/UtilitiesPage';
import {
  deployUserTaskProcess,
  expectProcessDefinitionState,
  resumeProcessDefinition,
} from '@requestHelpers';
import {uniquePrefixedId} from 'utils/constants';

const UI_REFRESH_TIMEOUT = 40_000;

const processDefinitionId = uniquePrefixedId('suspension-ui');
const latestName = `${processDefinitionId}-v2`;

let latestDefinitionKey: string;

test.beforeAll(async () => {
  await deployUserTaskProcess(processDefinitionId);
  const latest = await deployUserTaskProcess(processDefinitionId, '-v2');
  latestDefinitionKey = latest.processDefinitionKey;
});

test.afterAll(async ({request}) => {
  if (latestDefinitionKey) {
    await resumeProcessDefinition(request, latestDefinitionKey);
  }
});

test.describe('Operate Process Definition Suspension', () => {
  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('Suspend, find and resume a process definition version from the Processes page', async ({
    page,
    request,
    operateHomePage,
    operateProcessesPage,
    operateFiltersPanelPage,
  }) => {
    await navigateToAppHome(page, 'operate');
    await expect(operateHomePage.operateBanner).toBeVisible({
      timeout: UI_REFRESH_TIMEOUT,
    });
    await operateHomePage.clickProcessesTab();

    await test.step('suspend the latest version from the process header', async () => {
      await operateFiltersPanelPage.selectProcess(latestName);
      await operateProcessesPage
        .getDefinitionSuspensionButton('Suspend', latestName, 2)
        .click();
      await operateProcessesPage.confirmDefinitionSuspension('Suspend');

      await expect(
        page.getByText('Version 2 suspended', {exact: true}),
      ).toBeVisible({
        timeout: UI_REFRESH_TIMEOUT,
      });
      await expect(
        page.getByText('Version 1 is now the latest active version', {
          exact: true,
        }),
      ).toBeVisible();
      await expect(
        operateProcessesPage.getDefinitionSuspensionButton(
          'Resume',
          latestName,
          2,
        ),
      ).toBeEnabled();
      await expectProcessDefinitionState(
        request,
        latestDefinitionKey,
        'SUSPENDED',
      );
    });

    await test.step('mark the suspended and the latest active version', async () => {
      await operateFiltersPanelPage.processVersionFilter.click();
      await expect(
        operateFiltersPanelPage.getOptionByName('2 (Suspended)'),
      ).toBeVisible();
      await expect(
        operateFiltersPanelPage.getOptionByName('1 (Latest active)'),
      ).toBeVisible();
      await page.keyboard.press('Escape');
    });

    await test.step('find the process with the suspended definitions filter', async () => {
      await operateFiltersPanelPage.toggleSuspendedDefinitionsOnly();
      await operateFiltersPanelPage.selectProcess(latestName);
      await expect(operateFiltersPanelPage.processVersionFilter).toContainText(
        '2 (Suspended)',
      );
    });

    await test.step('resume the version from the process header', async () => {
      await operateProcessesPage
        .getDefinitionSuspensionButton('Resume', latestName, 2)
        .click();
      await operateProcessesPage.confirmDefinitionSuspension('Resume');

      await expect(
        page.getByText('Version 2 resumed', {exact: true}),
      ).toBeVisible({
        timeout: UI_REFRESH_TIMEOUT,
      });
      await expect(
        operateProcessesPage.getDefinitionSuspensionButton(
          'Suspend',
          latestName,
          2,
        ),
      ).toBeEnabled();
      await expectProcessDefinitionState(
        request,
        latestDefinitionKey,
        'ACTIVE',
      );
    });
  });
});
