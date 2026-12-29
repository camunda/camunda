/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from '@fixtures';
import {expect} from '@playwright/test';
import {navigateToApp} from '@pages/UtilitiesPage';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {
  assignUserTaskAndExpectAssigned,
  startUserTaskInstances,
} from '@requestHelpers';
import {LOGIN_CREDENTIALS} from 'utils/constants';
import {cancelProcessInstance} from 'utils/zeebeClient';

const instancesToCancel: string[] = [];

test.describe('Tasklist - Auto-select first available task', () => {
  test.beforeEach(async ({page, loginPage}) => {
    await navigateToApp(page, 'tasklist');
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL('/tasklist');
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async () => {
    await Promise.all(
      instancesToCancel.map((key) => cancelProcessInstance(key)),
    );
    instancesToCancel.length = 0;
  });

  test('should open the first task of the new list when the filter changes and the option is on', async ({
    request,
    page,
    taskPanelPage,
    taskDetailsPage,
    tasklistCustomFiltersPage,
  }) => {
    const {processDefinitionId, userTaskKeys} = await startUserTaskInstances(
      request,
      'auto-select-filter',
      instancesToCancel,
      2,
    );

    await expect(taskDetailsPage.detailsHeader).toBeHidden();
    await taskPanelPage.turnOnAutoSelect();
    await tasklistCustomFiltersPage.applyFilter({
      processName: processDefinitionId,
      status: 'Open',
    });
    await taskPanelPage.assertListedTasks(userTaskKeys);

    const [firstTask] = await taskPanelPage.listedTaskKeys();
    await expect(page).toHaveURL(new RegExp(`/tasklist/${firstTask}`));
    await expect(taskDetailsPage.detailsHeader).toContainText(
      processDefinitionId,
    );
    await expect(taskDetailsPage.assignToMeButton).toBeVisible();
  });

  test('should open the first available task after a task is completed when the option is on', async ({
    request,
    page,
    taskPanelPage,
    taskDetailsPage,
    tasklistCustomFiltersPage,
  }) => {
    const {processDefinitionId, userTaskKeys} = await startUserTaskInstances(
      request,
      'auto-select-on',
      instancesToCancel,
      3,
    );
    const [completed, ...remaining] = userTaskKeys;
    await assignUserTaskAndExpectAssigned(
      request,
      completed,
      LOGIN_CREDENTIALS.username,
    );

    await tasklistCustomFiltersPage.applyFilter({
      processName: processDefinitionId,
      status: 'Open',
    });
    await taskPanelPage.assertListedTasks(userTaskKeys);
    // Tasks on different partitions can be created in another order than their
    // instances were started, so the expected task comes from the list itself.
    const [firstRemaining] = (await taskPanelPage.listedTaskKeys()).filter(
      (userTaskKey) => userTaskKey !== completed,
    );
    await taskPanelPage.turnOnAutoSelect();

    await taskPanelPage.taskLinkByKey(completed).click();
    await expect(page).toHaveURL(new RegExp(`/tasklist/${completed}`));
    await taskDetailsPage.completeTaskButton.click();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await expect(page).toHaveURL(new RegExp(`/tasklist/${firstRemaining}`));
    await expect(taskDetailsPage.detailsHeader).toContainText(
      processDefinitionId,
    );
    await expect(taskDetailsPage.assignToMeButton).toBeVisible();
    await expect(taskDetailsPage.pickATaskHeader).toBeHidden();
    await taskPanelPage.assertListedTasks(remaining);
  });

  test('should not open another task after a task is completed when the option is off', async ({
    request,
    page,
    taskPanelPage,
    taskDetailsPage,
    tasklistCustomFiltersPage,
  }) => {
    const {processDefinitionId, userTaskKeys} = await startUserTaskInstances(
      request,
      'auto-select-off',
      instancesToCancel,
      2,
    );
    const [completed, remaining] = userTaskKeys;
    await assignUserTaskAndExpectAssigned(
      request,
      completed,
      LOGIN_CREDENTIALS.username,
    );

    await tasklistCustomFiltersPage.applyFilter({
      processName: processDefinitionId,
      status: 'Open',
    });
    await taskPanelPage.assertListedTasks(userTaskKeys);
    await expect(taskPanelPage.autoSelectSwitch).not.toBeChecked();

    await taskPanelPage.taskLinkByKey(completed).click();
    await expect(page).toHaveURL(new RegExp(`/tasklist/${completed}`));
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.assertListedTasks([remaining]);
    await expect(page).toHaveURL(/\/tasklist\?/);
    await expect(taskDetailsPage.pickATaskHeader).toBeVisible();
    await expect(taskDetailsPage.detailsHeader).toBeHidden();
  });
});
