/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {
  ElementInstanceKey,
  type DeploymentProcessResult,
} from '@camunda8/orchestration-cluster-api';
import {deployProcess} from '../data/deploy.ts';
import {createProcessInstance} from '../data/process-instance.ts';
import {ProcessInstancePage} from '../pages/operate/process-instance-page.ts';
import {expect, test} from '../test.ts';

test.describe('Retrying processes', {tag: '@operate'}, () => {
  let process: DeploymentProcessResult;

  test.beforeAll('deploy resources', async ({camunda}) => {
    process = await deployProcess(camunda, 'recoverable_process.bpmn');
  });

  test('recovers a failed process instance', async ({
    camunda,
    cleanup,
    page,
  }) => {
    const instancePage = new ProcessInstancePage(page);
    const instance = cleanup.use(
      await createProcessInstance(
        camunda,
        process.processDefinitionKey,
        (instance) => instance.hasIncident,
      ),
    );

    await test.step('Open failed process instance', async () => {
      await instancePage.goto(instance.processInstanceKey);
      await instancePage.dismissUpdateNoticeButton.click();
      await expect(instancePage.stateIcon('INCIDENT')).toBeVisible();
    });
    await test.step('Repair failed process instance', async () => {
      const variable = instancePage.variablesPanel.variable('count');

      await instancePage.variablesPanel.trigger.click();
      await expect(variable.container).toBeVisible();
      await variable.editButton.click();
      await variable.editField.fill('7');
      await variable.saveButton.click();

      await expect(
        instancePage.variablesPanel.variableUpdatedToast,
      ).toBeVisible();
    });
    await test.step('Retry the process instance', async () => {
      await instancePage.retryButton.click();
      await expect(instancePage.retryScheduledToast).toBeVisible();

      await expect(instancePage.stateIcon('COMPLETED')).toBeVisible({
        timeout: 15_000,
      });
    });
  });

  for (const [indexedValue, notice] of [
    [7, 'Variable updated'],
    [3, 'Variable saved. Refresh to check its current value.'],
  ] as const) {
    test(`editing count to 7 reports "${notice}" when search returns ${indexedValue}`, async ({
      camunda,
      cleanup,
      page,
    }) => {
      test.slow();
      const {processInstanceKey} = cleanup.use(
        await createProcessInstance(
          camunda,
          process.processDefinitionKey,
          (instance) => instance.hasIncident,
        ),
      );
      const writeCount = (count: number) =>
        camunda.createElementInstanceVariables({
          elementInstanceKey:
            ElementInstanceKey.assumeExists(processInstanceKey),
          variables: {count},
          local: true,
        });
      const instancePage = new ProcessInstancePage(page);
      await page.addLocatorHandler(instancePage.dismissUpdateNoticeButton, () =>
        instancePage.dismissUpdateNoticeButton.click(),
      );
      await instancePage.goto(processInstanceKey);
      await instancePage.variablesPanel.trigger.click();
      const row = instancePage.variablesPanel.variable('count').container;
      await row.getByRole('button', {name: /^Edit\b/i}).click();
      await row.getByRole('textbox').fill('7');

      const search = '**/v2/variables/search';
      await page.route(
        search,
        async (route) => {
          await writeCount(4);
          await camunda.searchVariables(
            {filter: {processInstanceKey, name: 'count'}},
            {
              consistency: {
                waitUpToMs: 15_000,
                predicate: ({items}) => items?.[0]?.value === '4',
              },
            },
          );
          await route.continue();
        },
        {times: 1},
      );
      const [staleRead] = await Promise.all([
        page.waitForResponse(search),
        row.getByRole('button', {name: /^Save\b/i}).click(),
      ]);
      await staleRead.finished();
      await expect(row.getByRole('button', {name: /^Exit\b/i})).toBeDisabled();
      await expect(
        page.getByText('Variable updated', {exact: true}),
      ).toBeHidden();

      await writeCount(indexedValue);
      await expect(page.getByText(notice, {exact: true})).toBeVisible({
        timeout: 90_000,
      });
      await expect(row.getByRole('button', {name: 'Copy count'})).toHaveText(
        String(indexedValue),
      );
    });
  }
});
