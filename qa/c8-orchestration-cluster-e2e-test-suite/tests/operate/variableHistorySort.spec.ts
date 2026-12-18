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
  expectVariableListed,
  setVariablesViaApi,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';

test.describe('Variable History - order, sort and count', () => {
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

  test('Sort the changes of a variable by time', async ({
    request,
    operateVariableHistoryPage,
  }) => {
    await test.step('Create amount and change it 3 times', async () => {
      processInstanceKey = await createProcessInstanceWithVariables(
        request,
        PROCESS_ID,
        {amount: 1},
      );
      for (const amount of [2, 3, 4]) {
        await setVariablesViaApi(request, processInstanceKey, {amount});
      }
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'amount'},
        4,
      );
      await expectVariableListed(request, {processInstanceKey, name: 'amount'});
    });

    await test.step('Open the history: latest first', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateVariableHistoryPage.openHistory('amount');
      await expect(operateVariableHistoryPage.count).toHaveText(
        '4 of 4 changes',
      );
      await expect(operateVariableHistoryPage.valueCells).toHaveText([
        '4',
        '3',
        '2',
        '1',
      ]);
      await expect(operateVariableHistoryPage.sortButton).toHaveAccessibleName(
        'Sort by time, currently latest first',
      );
    });

    await test.step('Sort by time: oldest first', async () => {
      await operateVariableHistoryPage.toggleSort();
      await expect(operateVariableHistoryPage.valueCells).toHaveText([
        '1',
        '2',
        '3',
        '4',
      ]);
      await expect(operateVariableHistoryPage.sortButton).toHaveAccessibleName(
        'Sort by time, currently oldest first',
      );
      await expect(operateVariableHistoryPage.count).toHaveText(
        '4 of 4 changes',
      );
    });
  });
});
