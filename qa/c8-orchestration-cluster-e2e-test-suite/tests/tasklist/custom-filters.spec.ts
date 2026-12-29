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
  completeUserTask,
  findUserTask,
  startUserTaskInstances,
} from '@requestHelpers';
import {LOGIN_CREDENTIALS, uniquePrefixedId} from 'utils/constants';
import {assertStatusCode} from 'utils/http';
import {cancelProcessInstance} from 'utils/zeebeClient';

const instancesToCancel: string[] = [];

test.describe('Tasklist - Custom filters', () => {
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

  // The assertions are in the page object.
  // eslint-disable-next-line playwright/expect-expect
  test('should list only the tasks that match the process and status of a custom filter', async ({
    request,
    taskPanelPage,
    tasklistCustomFiltersPage,
  }) => {
    const {
      processDefinitionId,
      processInstanceKeys: [completedInstance],
      userTaskKeys: [completedTask, openTask],
    } = await startUserTaskInstances(
      request,
      'custom-filter',
      instancesToCancel,
      2,
    );
    const {
      userTaskKeys: [otherTask],
    } = await startUserTaskInstances(
      request,
      'custom-filter-other',
      instancesToCancel,
    );
    await assertStatusCode(await completeUserTask(request, completedTask), 204);
    await findUserTask(request, completedInstance, 'COMPLETED');

    await taskPanelPage.assertTaskListed(otherTask);

    await test.step('Filter by process and open status', async () => {
      await tasklistCustomFiltersPage.applyFilter({
        processName: processDefinitionId,
        status: 'Open',
      });
      await taskPanelPage.assertListedTasks([openTask]);
    });

    await test.step('Filter by process and completed status', async () => {
      await tasklistCustomFiltersPage.applyFilter({
        processName: processDefinitionId,
        status: 'Completed',
      });
      await taskPanelPage.assertListedTasks([completedTask]);
    });
  });

  test('should keep a saved custom filter after a reload until it is deleted', async ({
    request,
    page,
    taskPanelPage,
    tasklistCustomFiltersPage,
  }) => {
    const {
      processDefinitionId,
      processInstanceKeys: [completedInstance],
      userTaskKeys: [completedTask, openTask],
    } = await startUserTaskInstances(
      request,
      'saved-filter',
      instancesToCancel,
      2,
    );
    const {
      userTaskKeys: [otherTask],
    } = await startUserTaskInstances(
      request,
      'saved-filter-other',
      instancesToCancel,
    );
    await assertStatusCode(await completeUserTask(request, completedTask), 204);
    await findUserTask(request, completedInstance, 'COMPLETED');
    const filterName = uniquePrefixedId('Test filter');

    await test.step('Save a named filter', async () => {
      await tasklistCustomFiltersPage.saveFilter(filterName, {
        processName: processDefinitionId,
        status: 'Open',
      });
      await taskPanelPage.assertListedTasks([openTask]);
    });

    await test.step('Reload and select the saved filter again', async () => {
      await taskPanelPage.filterBy('All open tasks');
      await page.reload();
      await taskPanelPage.assertTaskListed(otherTask);
      await tasklistCustomFiltersPage.selectSavedFilter(filterName);
      await taskPanelPage.assertListedTasks([openTask]);
    });

    await test.step('Delete the saved filter', async () => {
      await tasklistCustomFiltersPage.deleteFilter(filterName);
      await tasklistCustomFiltersPage.assertSelectedFilter('All open tasks');
      await taskPanelPage.assertTaskListed(otherTask);
      await page.reload();
      await tasklistCustomFiltersPage.expandFiltersPanel();
      await expect(
        tasklistCustomFiltersPage.savedFilter(filterName),
      ).toBeHidden();
    });
  });
});
