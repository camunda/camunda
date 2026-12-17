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
import {assertStatusCode} from 'utils/http';
import {
  completeUserTask,
  createProcessInstanceWithVariables,
  expectVariableHistoryCount,
  expectVariableListed,
  findUserTask,
  setVariablesViaApi,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';
const USER_TASK_NAME = 'Review amount';

test.describe('Variable History - element link and filter', () => {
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

  test('Select the element of a change and filter by it', async ({
    request,
    operateProcessInstancePage,
    operateVariableHistoryPage,
  }) => {
    await test.step('Change amount in a user task and through the API', async () => {
      processInstanceKey = await createProcessInstanceWithVariables(
        request,
        PROCESS_ID,
        {amount: 1},
      );
      const userTaskKey = await findUserTask(
        request,
        processInstanceKey,
        'CREATED',
        'review_amount',
      );
      await assertStatusCode(
        await completeUserTask(request, userTaskKey, {
          variables: {amount: 2},
        }),
        204,
      );
      await setVariablesViaApi(request, processInstanceKey, {amount: 3});
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'amount'},
        3,
      );
      await expectVariableListed(request, {processInstanceKey, name: 'amount'});
    });

    await test.step('Click the user task in the Element column', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateVariableHistoryPage.openHistory('amount');
      await operateVariableHistoryPage.clickElementInChange(1, USER_TASK_NAME);
      await expect(
        operateProcessInstancePage.getTreeItem(USER_TASK_NAME, true),
      ).toHaveAttribute('aria-selected', 'true');
      await expect(operateVariableHistoryPage.heading).toHaveText(
        'History of amount',
      );
    });

    await test.step('Show only the changes at the user task', async () => {
      await operateVariableHistoryPage.filterBySelection();
      await expect(operateVariableHistoryPage.filterChip).toHaveText(
        `Filtered by: ${USER_TASK_NAME}`,
      );
      await expect(operateVariableHistoryPage.count).toHaveText(
        '1 of 1 change',
      );
      await expect(operateVariableHistoryPage.valueCells).toHaveText(['2']);
    });

    await test.step('Remove the filter', async () => {
      await operateVariableHistoryPage.removeFilter();
      await expect(operateVariableHistoryPage.filterChip).toBeHidden();
      await expect(operateVariableHistoryPage.count).toHaveText(
        '3 of 3 changes',
      );
      await expect(operateVariableHistoryPage.changeRows).toHaveCount(3);
    });
  });
});
