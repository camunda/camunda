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
import {navigateToAppHome} from '@pages/UtilitiesPage';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {waitForProcessInstances} from 'utils/incidentsHelper';
import {
  deployUserTaskProcessVersions,
  resumeDefinitionAndWait,
  searchAuditLogItems,
  suspendDefinitionAndWait,
} from '@requestHelpers';
import {defaultAssertionOptions, uniquePrefixedId} from 'utils/constants';

type ProcessInstance = {
  processInstanceKey: string;
};

let process: {
  instance: ProcessInstance;
};

test.beforeAll(async ({request}) => {
  await deploy(['./resources/orderProcess_v_1.bpmn']);

  const instance = await createSingleInstance('orderProcess', 1, {
    paid: false,
  });

  process = {
    instance: {processInstanceKey: instance.processInstanceKey},
  };

  await waitForProcessInstances(request, [instance.processInstanceKey], 1);
});

test.describe('Audit Log (Operations Log)', () => {
  test.beforeEach(async ({page, operateHomePage}) => {
    await navigateToAppHome(page, 'operate');
    await expect(operateHomePage.operateBanner).toBeVisible();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('Operations Log page is accessible and shows table headers', async ({
    operateOperationsLogPage,
  }) => {
    await operateOperationsLogPage.gotoOperationsLogPage();

    await expect(operateOperationsLogPage.operationsLogHeading).toBeVisible();

    await expect(
      operateOperationsLogPage.operationTypeColumnHeader,
    ).toBeVisible();
    await expect(operateOperationsLogPage.entityTypeColumnHeader).toBeVisible();
    await expect(operateOperationsLogPage.entityKeyColumnHeader).toBeVisible();
    await expect(operateOperationsLogPage.actorColumnHeader).toBeVisible();
    await expect(operateOperationsLogPage.dateColumnHeader).toBeVisible();
  });

  test('Audit log entries are visible after instance creation', async ({
    operateOperationsLogPage,
  }) => {
    await operateOperationsLogPage.gotoOperationsLogPage();

    await expect
      .poll(async () => operateOperationsLogPage.getRowCount(), {
        timeout: 60000,
      })
      .toBeGreaterThan(1);
  });

  test('Audit log entries can be filtered by process instance key', async ({
    operateOperationsLogPage,
  }) => {
    const {processInstanceKey} = process.instance;

    await operateOperationsLogPage.gotoOperationsLogPage({
      searchParams: {processInstanceKey},
    });

    await expect(operateOperationsLogPage.operationsLogHeading).toBeVisible();

    await expect(operateOperationsLogPage.processInstanceKeyFilter).toHaveValue(
      processInstanceKey,
    );

    await expect
      .poll(async () => operateOperationsLogPage.getRowCount(), {
        timeout: 60000,
      })
      .toBeGreaterThan(1);

    await expect(
      operateOperationsLogPage.processInstanceCells.first(),
    ).toBeVisible();
  });

  test('Operations Log page title is correct', async ({
    page,
    operateOperationsLogPage,
  }) => {
    await operateOperationsLogPage.gotoOperationsLogPage();
    await expect(page).toHaveTitle('Operate: Operations Log');
  });

  test('Operations Log lists definition suspend and resume and filters them by version', async ({
    request,
    operateOperationsLogPage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-ui-audit');
    const [v1, v2] = await deployUserTaskProcessVersions(
      processDefinitionId,
      2,
    );
    await suspendDefinitionAndWait(request, v1!.processDefinitionKey);
    await resumeDefinitionAndWait(request, v1!.processDefinitionKey);
    await suspendDefinitionAndWait(request, v2!.processDefinitionKey);
    await expect(async () => {
      const entries = await searchAuditLogItems(request, {processDefinitionId});
      expect(
        entries
          .filter((entry) =>
            ['SUSPEND', 'RESUME'].includes(entry.operationType),
          )
          .map((entry) => [entry.operationType, entry.entityKey])
          .sort(),
      ).toEqual(
        // each request by key: its version entry and its request entry
        [
          ['RESUME', v1!.processDefinitionKey],
          ['RESUME', v1!.processDefinitionKey],
          ['SUSPEND', v1!.processDefinitionKey],
          ['SUSPEND', v1!.processDefinitionKey],
          ['SUSPEND', v2!.processDefinitionKey],
          ['SUSPEND', v2!.processDefinitionKey],
        ].sort(),
      );
    }).toPass(defaultAssertionOptions);

    await operateOperationsLogPage.gotoWithDefinitionSuspension({
      process: processDefinitionId,
    });

    const suspendRows =
      operateOperationsLogPage.rowsWithOperationType('Suspend');
    const resumeRows = operateOperationsLogPage.rowsWithOperationType('Resume');
    await expect(suspendRows).toHaveCount(4, {timeout: 30_000});
    await expect(resumeRows).toHaveCount(2);
    await expect(operateOperationsLogPage.operationsLogTable).toContainText(
      v2!.processDefinitionKey,
    );
    for (const row of [
      ...(await suspendRows.all()),
      ...(await resumeRows.all()),
    ]) {
      await expect(row).toContainText('Resource');
      await expect(row).toContainText('demo');
    }

    await operateOperationsLogPage.openVersionFilter();
    await expect(operateOperationsLogPage.versionOptions).toHaveText([
      'All versions',
      '2 (Suspended)',
      '1',
    ]);
    await operateOperationsLogPage.selectVersion('1');

    await expect(suspendRows).toHaveCount(2, {timeout: 30_000});
    await expect(resumeRows).toHaveCount(2);
    await expect(operateOperationsLogPage.operationsLogTable).toContainText(
      v1!.processDefinitionKey,
    );
    await expect(operateOperationsLogPage.operationsLogTable).not.toContainText(
      v2!.processDefinitionKey,
    );
  });

  test('Operations Log shows empty state when no results match filters', async ({
    page,
    operateOperationsLogPage,
  }) => {
    await operateOperationsLogPage.gotoOperationsLogPage({
      searchParams: {processInstanceKey: '0'},
    });

    await expect(page.getByText(/no operations log found/i)).toBeVisible();
  });
});
