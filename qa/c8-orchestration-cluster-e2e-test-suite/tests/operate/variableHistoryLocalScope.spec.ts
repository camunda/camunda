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
  searchElementInstanceByElementIdAndState,
  setVariablesViaApi,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';
const USER_TASK_NAME = 'Review amount';

test.describe('Variable History - local variable scope', () => {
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

  test('Show the history of a local and a global variable', async ({
    request,
    operateProcessInstancePage,
    operateVariableHistoryPage,
  }) => {
    await test.step('Set a global and a local note', async () => {
      processInstanceKey = await createProcessInstanceWithVariables(
        request,
        PROCESS_ID,
        {amount: 1},
      );
      await setVariablesViaApi(request, processInstanceKey, {note: 'global'});
      const userTaskInstanceKey =
        await searchElementInstanceByElementIdAndState(
          request,
          processInstanceKey,
          'review_amount',
          'ACTIVE',
        );
      await setVariablesViaApi(
        request,
        userTaskInstanceKey,
        {note: 'local'},
        true,
      );
      await setVariablesViaApi(
        request,
        userTaskInstanceKey,
        {note: 'local updated'},
        true,
      );
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'note', scopeKey: userTaskInstanceKey},
        2,
      );
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'note', scopeKey: processInstanceKey},
        1,
      );
      await expectVariableListed(request, {
        processInstanceKey,
        name: 'note',
        scopeKey: userTaskInstanceKey,
      });
      await expectVariableListed(request, {
        processInstanceKey,
        name: 'note',
        scopeKey: processInstanceKey,
      });
    });

    await test.step('Open the history of the local note', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateProcessInstancePage.clickTreeItem(USER_TASK_NAME, true);
      await operateProcessInstancePage.clickVariablesTab();
      await operateVariableHistoryPage.openHistory('note');
      await expect(operateVariableHistoryPage.scope).toHaveText(
        `Local · ${USER_TASK_NAME}`,
      );
      await expect(operateVariableHistoryPage.valueCells).toHaveText([
        '"local updated"',
        '"local"',
      ]);
    });

    await test.step('Open the history of the global note', async () => {
      await operateVariableHistoryPage.goBack();
      await operateProcessInstancePage.navigateToRootScope();
      await operateProcessInstancePage.clickVariablesTab();
      await operateVariableHistoryPage.openHistory('note');
      await expect(operateVariableHistoryPage.scope).toHaveText('Global');
      await expect(operateVariableHistoryPage.valueCells).toHaveText([
        '"global"',
      ]);
    });
  });
});
