/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {publicTest as test} from 'fixtures';
import {expect} from '@playwright/test';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {
  cleanupAuthorizations,
  createComponentAuthorization,
  createInstancesUntilSearchable,
  createUser,
  deployUserTaskProcess,
  deployUserTaskProcessVersions,
  expectBatchItemsCompleted,
  expectProcessDefinitionStateByKey,
  expectProcessInstanceCount,
  suspendDefinitionAndWait,
  suspendIncludingInstances,
  waitUntilUserHasComponentAccess,
} from '@requestHelpers';
import {cancelProcessInstance} from 'utils/zeebeClient';
import {cleanupUsers} from 'utils/usersCleanup';
import {extendedAssertionOptions, uniquePrefixedId} from 'utils/constants';
import {CREATE_COMPONENT_AUTHORIZATION} from 'utils/beans/requestBeans';
import {navigateToApp} from '@pages/UtilitiesPage';

const INSTANCE_COUNT = 3;

test.describe('Operate Process Definition Suspension', () => {
  let instancesToCancel: string[] = [];

  test.beforeEach(async ({page, loginPage, operateHomePage}) => {
    instancesToCancel = [];
    await navigateToApp(page, 'operate');
    await loginPage.login('demo', 'demo');
    await expect(operateHomePage.operateBanner).toBeVisible();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
    for (const processInstanceKey of instancesToCancel) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test('The version filter labels the suspended and the latest active version', async ({
    request,
    operateProcessesPage,
    operateFiltersPanelPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-ui-labels');
    const [, , v3] = await deployUserTaskProcessVersions(
      processDefinitionId,
      3,
    );
    await suspendDefinitionAndWait(request, v3!.processDefinitionKey);

    await operateProcessesPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
      version: 'all',
    });

    const options = await operateFiltersPanelPage.openVersionOptions();
    await expect(options).toHaveText([
      'All versions',
      '3 (Suspended)',
      '2 (Latest active)',
      '1',
    ]);
  });

  test('Suspending a version together with its running instances suspends them in one batch', async ({
    request,
    page,
    operateProcessesPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-ui-cascade');
    const {processDefinitionKey} =
      await deployUserTaskProcess(processDefinitionId);
    const instanceKeys = await createInstancesUntilSearchable(
      request,
      processDefinitionKey,
      INSTANCE_COUNT,
      (key) => instancesToCancel.push(key),
    );

    await operateProcessesPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
      version: '1',
    });
    await operateProcessesPage.suspendDefinition({
      includeProcessInstances: true,
    });

    await expect(
      operateProcessesPage.notification('Version 1 suspended'),
    ).toBeVisible({timeout: 60_000});
    await expect(operateProcessesPage.definitionSuspendedTag).toBeVisible();
    await expect(operateProcessesPage.resumeDefinitionButton).toBeVisible();
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'SUSPENDED',
    );

    // The toast links the batch the cascade created, which identifies it
    // without guessing among other batches.
    await operateProcessesPage.clickGoToOperationDetailsButton();
    await expect(page).toHaveURL(/\/operate\/batch-operations\/\d+/);
    const batchOperationKey = new URL(page.url()).pathname.split('/').pop()!;
    await expectBatchItemsCompleted(request, batchOperationKey, instanceKeys);
    await expectProcessInstanceCount(
      request,
      {processDefinitionKey, state: 'SUSPENDED'},
      INSTANCE_COUNT,
      extendedAssertionOptions,
    );
  });

  test('Suspending a version without its instances leaves them running', async ({
    request,
    operateProcessesPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-ui-only');
    const {processDefinitionKey} =
      await deployUserTaskProcess(processDefinitionId);
    await createInstancesUntilSearchable(
      request,
      processDefinitionKey,
      INSTANCE_COUNT,
      (key) => instancesToCancel.push(key),
    );

    await operateProcessesPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
      version: '1',
    });
    await operateProcessesPage.suspendDefinition({
      includeProcessInstances: false,
    });

    // The toast links a batch only when the request created one.
    const toast = operateProcessesPage.notification('Version 1 suspended');
    await expect(toast).toBeVisible({timeout: 60_000});
    await expect(toast).not.toContainText('Go to operation details');
    await expect(operateProcessesPage.definitionSuspendedTag).toBeVisible();
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'SUSPENDED',
    );
    await expectProcessInstanceCount(
      request,
      {processDefinitionKey, state: 'ACTIVE'},
      INSTANCE_COUNT,
      extendedAssertionOptions,
    );
  });

  test('Resuming a version without its instances leaves them suspended', async ({
    request,
    operateProcessesPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-resume-ui-only');
    const {processDefinitionKey} =
      await deployUserTaskProcess(processDefinitionId);
    const instanceKeys = await createInstancesUntilSearchable(
      request,
      processDefinitionKey,
      INSTANCE_COUNT,
      (key) => instancesToCancel.push(key),
    );
    const {batchOperationKey} = await suspendIncludingInstances(request, {
      processDefinitionKey,
    });
    await expectBatchItemsCompleted(request, batchOperationKey, instanceKeys);
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'SUSPENDED',
    );

    await operateProcessesPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
      version: '1',
    });
    await operateProcessesPage.resumeDefinition({
      includeProcessInstances: false,
    });

    const toast = operateProcessesPage.notification('Version 1 resumed');
    await expect(toast).toBeVisible({timeout: 60_000});
    await expect(toast).not.toContainText('Go to operation details');
    await expect(operateProcessesPage.suspendDefinitionButton).toBeVisible();
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'ACTIVE',
    );
    await expectProcessInstanceCount(
      request,
      {processDefinitionKey, state: 'SUSPENDED'},
      INSTANCE_COUNT,
      extendedAssertionOptions,
    );
  });

  test('Resuming a version together with its suspended instances resumes them', async ({
    request,
    operateProcessesPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-resume-ui-cascade');
    const {processDefinitionKey} =
      await deployUserTaskProcess(processDefinitionId);
    const instanceKeys = await createInstancesUntilSearchable(
      request,
      processDefinitionKey,
      INSTANCE_COUNT,
      (key) => instancesToCancel.push(key),
    );
    const {batchOperationKey} = await suspendIncludingInstances(request, {
      processDefinitionKey,
    });
    await expectBatchItemsCompleted(request, batchOperationKey, instanceKeys);
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'SUSPENDED',
    );

    await operateProcessesPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
      version: '1',
    });
    await operateProcessesPage.resumeDefinition({
      includeProcessInstances: true,
    });

    const toast = operateProcessesPage.notification('Version 1 resumed');
    await expect(toast).toBeVisible({timeout: 60_000});
    await expect(toast).toContainText('Go to operation details');
    await expect(operateProcessesPage.suspendDefinitionButton).toBeVisible();
    await expect(operateProcessesPage.definitionSuspendedTag).toBeHidden();
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'ACTIVE',
    );
    await expectProcessInstanceCount(
      request,
      {processDefinitionKey, state: 'ACTIVE'},
      INSTANCE_COUNT,
      extendedAssertionOptions,
    );
  });
});

test.describe('Operate Process Definition Suspension — authorization', () => {
  const authorizationKeys: string[] = [];
  const usernames: string[] = [];

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async ({request}) => {
    await cleanupAuthorizations(request, authorizationKeys);
    await cleanupUsers(request, usernames);
  });

  test('A user without SUSPEND_PROCESS_DEFINITION is told the resume is not permitted', async ({
    request,
    page,
    loginPage,
    operateHomePage,
    operateProcessesPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-ui-forbidden');
    const {processDefinitionKey} =
      await deployUserTaskProcess(processDefinitionId);
    await suspendDefinitionAndWait(request, processDefinitionKey);

    const viewer = await createUser(request);
    usernames.push(viewer.username);
    authorizationKeys.push(
      await createComponentAuthorization(
        request,
        CREATE_COMPONENT_AUTHORIZATION('USER', viewer.username),
      ),
      await createComponentAuthorization(request, {
        ownerId: viewer.username,
        ownerType: 'USER',
        resourceId: processDefinitionId,
        resourceType: 'PROCESS_DEFINITION',
        permissionTypes: ['READ_PROCESS_DEFINITION', 'READ_PROCESS_INSTANCE'],
      }),
    );
    await waitUntilUserHasComponentAccess(request, viewer);

    await navigateToApp(page, 'operate');
    await loginPage.login(viewer.username, viewer.password);
    await expect(operateHomePage.operateBanner).toBeVisible();
    await operateProcessesPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
      version: '1',
    });
    await operateProcessesPage.resumeDefinition({
      includeProcessInstances: false,
    });

    const toast = operateProcessesPage.notification(
      "You don't have permission to perform this operation",
    );
    await expect(toast).toBeVisible({timeout: 30_000});
    await expect(toast).toContainText(
      'Contact the administrator if you need access.',
    );
    await expectProcessDefinitionStateByKey(
      request,
      processDefinitionKey,
      'SUSPENDED',
    );
  });
});
