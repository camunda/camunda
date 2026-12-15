/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {cancelProcessInstance, deploy} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {
  createProcessInstanceWithVariables,
  expectVariableHistoryCount,
  expectVariableValue,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';

test.describe('Variable History - open the history after a user edit', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    // CI passes RDBMS; the local Compose overlay uses rdbms-postgres.
    /^rdbms/i.test(process.env.DATABASE ?? ''),
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158',
  );

  let processInstanceKey = '';

  test.beforeAll(async () => {
    await deploy(['./resources/variable_history_operate_process.bpmn']);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
    if (processInstanceKey) {
      await cancelProcessInstance(processInstanceKey);
      processInstanceKey = '';
    }
  });

  test('Open the history of a variable after editing it', async ({
    request,
    operateProcessInstancePage,
    operateVariableHistoryPage,
  }) => {
    await test.step('Create an instance with amount = 1', async () => {
      processInstanceKey = await createProcessInstanceWithVariables(
        request,
        PROCESS_ID,
        {amount: 1},
      );
      // Open Operate only once amount is searchable, or its variable list
      // can load empty.
      await expectVariableValue(
        request,
        {processInstanceKey, name: 'amount'},
        '1',
      );
    });

    await test.step('Edit amount to 2 in Operate', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateProcessInstancePage.clickEditVariableButton('amount');
      await operateProcessInstancePage.clickVariableValueInput('amount');
      await operateProcessInstancePage.clearVariableValueInput();
      await operateProcessInstancePage.fillVariableValueInput('2');
      await operateProcessInstancePage.clickSaveVariableButton();
      await expect(operateProcessInstancePage.variableSpinner).toBeHidden({
        timeout: 60000,
      });
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'amount'},
        2,
      );
    });

    await test.step('Open the history of amount', async () => {
      await operateVariableHistoryPage.openHistory('amount');
      await expect(operateVariableHistoryPage.scope).toHaveText('Global');
      await expect(operateVariableHistoryPage.currentValue).toHaveText('2');
      await expect(operateVariableHistoryPage.changeRows).toHaveCount(2);
      await expect(
        operateVariableHistoryPage.changeCell(0, 'actor'),
      ).toHaveText(/^demo\s*User$/);
      await expect(
        operateVariableHistoryPage.changeCell(0, 'operation'),
      ).toHaveText('Variables set');
      await expect(
        operateVariableHistoryPage.changeCell(0, 'value'),
      ).toHaveText('2');
    });

    await test.step('Go back to the variables', async () => {
      await operateVariableHistoryPage.goBack();
      await expect(operateVariableHistoryPage.panel).toBeHidden();
      await expect(operateProcessInstancePage.variablesList).toBeVisible();
      await expect(
        operateVariableHistoryPage.viewHistoryButton('amount'),
      ).toBeFocused();
    });
  });
});
