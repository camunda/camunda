/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect} from '@playwright/test';
import {publicTest as test} from 'fixtures';
import {deploy, waitForLatestProcessVersion} from 'utils/zeebeClient';
import {navigateToApp} from '@pages/UtilitiesPage';
import {sleep} from 'utils/sleep';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {waitForAssertion} from 'utils/waitForAssertion';
import {buildUrl, jsonHeaders} from 'utils/http';
import {
  deployUserTaskProcessVersions,
  findUserTask,
  searchProcessInstances,
  suspendDefinitionAndWait,
} from '@requestHelpers';
import {cancelProcessInstance} from 'utils/zeebeClient';
import {defaultAssertionOptions, uniquePrefixedId} from 'utils/constants';

test.beforeAll(async () => {
  await deploy([
    './resources/user_process.bpmn',
    './resources/processWithStartNodeFormDeployed.bpmn',
    './resources/create_invoice.form',
  ]);
  await sleep(2000);
});

test.describe('process page', () => {
  test.beforeEach(async ({page, loginPage, taskPanelPage}) => {
    await navigateToApp(page, 'tasklist');
    await loginPage.login('demo', 'demo');
    await expect(taskPanelPage.taskListPageBanner).toBeVisible();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('process page navigation', async ({
    tasklistHeader,
    page,
    tasklistProcessesPage,
  }) => {
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await expect(page.getByText('Start your process on demand')).toBeVisible();
    await tasklistProcessesPage.cancelButton.click();
    await expect(page.getByText('Welcome to Tasklist')).toBeVisible();

    await tasklistHeader.clickProcessesTab();
    await tasklistProcessesPage.continueButton.click();
    await expect(page.getByText('Search processes')).toBeVisible();
  });

  test('process searching', async ({
    page,
    tasklistHeader,
    tasklistProcessesPage,
  }) => {
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.searchForProcess('fake_process');
    await expect(
      page.getByText('We could not find any process with that name'),
    ).toBeVisible();

    await tasklistProcessesPage.searchForProcess('User_Process');
    await expect(
      page.getByText('We could not find any process with that name'),
    ).toBeHidden();

    await expect(tasklistProcessesPage.processTile).toHaveCount(1);
    await expect(tasklistProcessesPage.processTile).toContainText(
      'User_Process',
    );
  });

  test('start process instance', async ({
    page,
    tasklistHeader,
    tasklistProcessesPage,
    taskDetailsPage,
  }) => {
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.searchForProcess('User_Process');
    await expect(tasklistProcessesPage.processTile).toHaveCount(1);

    await tasklistProcessesPage.startProcessButton.click();
    await expect(page.getByText('Process has started')).toBeVisible();
    await expect(tasklistProcessesPage.startProcessButton).toBeHidden();
    await expect(page.getByText('Waiting for tasks...')).toBeVisible();
    await expect(taskDetailsPage.assignToMeButton).toBeVisible({
      timeout: 60000,
    });
  });

  test('complete task started by process instance', async ({
    page,
    request,
    tasklistHeader,
    tasklistProcessesPage,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.searchForProcess('User_Process');
    await expect(tasklistProcessesPage.processTile).toHaveCount(1);

    const [startResponse] = await Promise.all([
      page.waitForResponse(
        (response) =>
          response.request().method() === 'POST' &&
          /\/v2\/process-instances$/.test(new URL(response.url()).pathname),
      ),
      tasklistProcessesPage.startProcessButton.click(),
    ]);
    expect(startResponse.status()).toBe(200);
    const {processInstanceKey} = await startResponse.json();
    const userTaskKey = await findUserTask(
      request,
      String(processInstanceKey),
      'CREATED',
    );

    await tasklistHeader.clickTasksTab();
    await taskPanelPage.openTaskByKey(userTaskKey, {timeout: 60000});

    await taskDetailsPage.clickAssignToMeButton();
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(page.getByText('Task completed')).toBeVisible();
  });

  const NOT_FOUND_MESSAGE = 'We could not find any process with that name';

  test('filter processes by "Requires form input to start"', async ({
    page,
    tasklistHeader,
    tasklistProcessesPage,
  }) => {
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.filterByStartForm(
      'Requires form input to start',
    );

    // A process with a start form is shown under this filter, tagged.
    await tasklistProcessesPage.searchForProcess(
      'processWithStartNodeFormDeployed',
    );
    await expect(tasklistProcessesPage.processTile).toHaveCount(1, {
      timeout: 30000,
    });
    await expect(
      tasklistProcessesPage.requiresFormInputTagFor(
        'processWithStartNodeFormDeployed',
      ),
    ).toHaveText('Requires form input');

    // A process without a start form is excluded by this filter.
    await tasklistProcessesPage.searchForProcess('User_Process');
    await expect(page.getByText(NOT_FOUND_MESSAGE)).toBeVisible();
    await expect(tasklistProcessesPage.processTile).toHaveCount(0);
  });

  test('filter processes by "Does not require form input to start"', async ({
    page,
    tasklistHeader,
    tasklistProcessesPage,
  }) => {
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.filterByStartForm(
      'Does not require form input to start',
    );

    // A process without a start form is shown under this filter and not tagged.
    await tasklistProcessesPage.searchForProcess('User_Process');
    await expect(tasklistProcessesPage.processTile).toHaveCount(1, {
      timeout: 30000,
    });
    await expect(tasklistProcessesPage.processTile).toContainText(
      'User_Process',
    );
    await expect(
      tasklistProcessesPage.requiresFormInputTagFor('User_Process'),
    ).toBeHidden();

    // A process with a start form is excluded by this filter.
    await tasklistProcessesPage.searchForProcess(
      'processWithStartNodeFormDeployed',
    );
    await expect(page.getByText(NOT_FOUND_MESSAGE)).toBeVisible();
    await expect(tasklistProcessesPage.processTile).toHaveCount(0);
  });

  test('complete process with start node having deployed form', async ({
    page,
    tasklistHeader,
    taskDetailsPage,
    tasklistProcessesPage,
    taskPanelPage,
  }) => {
    test.slow();
    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.searchForProcess(
      'processWithStartNodeFormDeployed',
    );
    await expect(tasklistProcessesPage.processTile).toHaveCount(1, {
      timeout: 30000,
    });

    await tasklistProcessesPage.clickStartProcessButton(
      'processWithStartNodeFormDeployed',
    );
    await taskDetailsPage.fillTextInput('Client Name*', 'Jon');
    await taskDetailsPage.fillTextInput('Client Address*', 'Earth');
    await taskDetailsPage.fillDatetimeField('Invoice Date', '1/1/3000');
    await taskDetailsPage.fillDatetimeField('Due Date', '1/2/3000');
    await taskDetailsPage.selectDropdownOption(
      'USD - United States Dollar',
      'EUR - Euro',
    );
    await taskDetailsPage.fillTextInput('Invoice Number*', '123');
    await taskDetailsPage.addDynamicListRow();
    await sleep(500);

    await taskDetailsPage.fillDynamicList('Item Name*', 'Laptop');
    await taskDetailsPage.fillDynamicList('Unit Price*', '1');
    await taskDetailsPage.fillDynamicList('Quantity*', '2');

    await expect(page.getByText('EUR 231')).toBeVisible();
    await expect(page.getByText('EUR 264')).toBeVisible();
    await expect(page.getByText('Total: EUR 544.5')).toBeVisible();
    await sleep(500);
    await tasklistProcessesPage.clickStartProcessSubButton();

    await tasklistHeader.clickTasksTab();
    // The task resulting from a start-form submission can take longer than
    // the default 10s to become searchable (process instantiation + task
    // creation + indexing), same as the 60s budget task-details.spec.ts
    // gives its processWithDeployedForm case.
    await taskPanelPage.openTask('processStartedByForm_user_task', {
      timeout: 60000,
    });
    await expect(
      page.getByText('{"name":"jon","address":"earth"}'),
    ).toBeVisible({timeout: 60000});
    await expect(page.getByText('EUR')).toBeVisible();
    await expect(page.getByText('3000-01-01')).toBeVisible();
    await expect(page.getByText('3000-01-02')).toBeVisible();
    await expect(page.getByText('123')).toBeVisible();
    await expect(
      page.getByText(
        '[{"itemName":"laptop1","unitPrice":11,"quantity":21},{"itemName":"laptop2","unitPrice":12,"quantity":22}]',
      ),
    ).toBeVisible();
    await taskDetailsPage.clickAssignToMeButton();
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible({
      timeout: 60000,
    });
  });

  // Regression test for https://github.com/camunda/camunda/issues/40045
  test('show only the latest version of a process definition', async ({
    page,
    request,
    tasklistHeader,
    tasklistProcessesPage,
    taskPanelPage,
  }) => {
    await deploy(['./resources/latest_version_process.form']);
    await deploy(['./resources/latest_version_process_v1.bpmn']);
    const deployment = await deploy([
      './resources/latest_version_process_v2.bpmn',
    ]);
    await waitForLatestProcessVersion(
      'Latest_Version_Process',
      deployment.processes[0].processDefinitionVersion,
    );

    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();

    await tasklistProcessesPage.searchForProcess('Latest_Version_Process');

    await waitForAssertion({
      assertion: async () => {
        await expect(tasklistProcessesPage.processTile).toHaveCount(1);
        await expect(tasklistProcessesPage.processTile).toContainText(
          'Latest Version Process',
        );
      },
      onFailure: async () => {
        await page.reload();
        if (await tasklistProcessesPage.continueButton.isVisible()) {
          await tasklistProcessesPage.continueButton.click();
        }
        await tasklistProcessesPage.searchForProcess('Latest_Version_Process');
      },
    });

    await tasklistProcessesPage.startProcessButton.click();
    await expect(page.getByText('Process has started')).toBeVisible();

    await tasklistHeader.clickTasksTab();
    await taskPanelPage.assertTaskCardVisible('Latest Version Task V2', {
      timeout: 60000,
    });
    await expect(async () => {
      const response = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {filter: {name: 'Latest Version Task V1'}},
      });
      expect(response.status()).toBe(200);
      expect((await response.json()).page.totalItems).toBe(0);
    }).toPass({timeout: 60000});
  });
});

test.describe('process page with a suspended latest version', () => {
  let instancesToCancel: string[] = [];

  test.beforeEach(async ({page, loginPage, taskPanelPage}) => {
    instancesToCancel = [];
    await navigateToApp(page, 'tasklist');
    await loginPage.login('demo', 'demo');
    await expect(taskPanelPage.taskListPageBanner).toBeVisible();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
    for (const processInstanceKey of instancesToCancel) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test('start process uses the latest active version', async ({
    page,
    request,
    tasklistHeader,
    tasklistProcessesPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-tasklist');
    const [activeVersion, suspendedVersion] =
      await deployUserTaskProcessVersions(processDefinitionId, 2);
    await suspendDefinitionAndWait(
      request,
      suspendedVersion!.processDefinitionKey,
    );

    await tasklistHeader.clickProcessesTab();
    await expect(page).toHaveURL('/tasklist/processes');
    await tasklistProcessesPage.continueButton.click();
    await tasklistProcessesPage.searchForProcess(processDefinitionId);

    // Version 2 carries the name with the "-v2" suffix, so the tile's name
    // tells which version it starts.
    await expect(tasklistProcessesPage.processTile).toHaveCount(1);
    await expect(
      tasklistProcessesPage.processTileHeading(processDefinitionId),
    ).toBeVisible();

    await tasklistProcessesPage.clickStartProcessButton(processDefinitionId);
    await expect(page.getByText('Process has started')).toBeVisible();

    await expect(async () => {
      const instances = await searchProcessInstances(request, {
        processDefinitionId,
      });
      instancesToCancel = instances.map(
        (instance) => instance.processInstanceKey,
      );
      expect(
        instances.map((instance) => instance.processDefinitionKey),
      ).toEqual([activeVersion!.processDefinitionKey]);
    }).toPass(defaultAssertionOptions);
  });
});
