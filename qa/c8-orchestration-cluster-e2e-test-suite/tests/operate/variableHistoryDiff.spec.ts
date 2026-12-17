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
import {defaultAssertionOptions} from 'utils/constants';
import {
  createProcessInstanceWithVariables,
  expectVariableHistoryCount,
  expectVariableListed,
  setVariablesViaApi,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';
const LARGE_VALUE = {filler: 'a'.repeat(9000), end: 'theEnd'};

test.describe('Variable History - change details and full diff', () => {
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

  test('Show the details and the full diff of a change', async ({
    page,
    request,
    operateVariableHistoryPage,
  }) => {
    await test.step('Change amount from 1 to 2 and set a large variable', async () => {
      processInstanceKey = await createProcessInstanceWithVariables(
        request,
        PROCESS_ID,
        {amount: 1},
      );
      await setVariablesViaApi(request, processInstanceKey, {amount: 2});
      await setVariablesViaApi(request, processInstanceKey, {
        large: LARGE_VALUE,
      });
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'amount'},
        2,
      );
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'large'},
        1,
      );
      await expectVariableListed(request, {processInstanceKey, name: 'amount'});
      await expectVariableListed(request, {processInstanceKey, name: 'large'});
    });

    await test.step('Expand the latest change of amount', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateVariableHistoryPage.openHistory('amount');
      await operateVariableHistoryPage.expandChange(0);
      await expect(operateVariableHistoryPage.previousValue()).toHaveText('1');
      await expect(operateVariableHistoryPage.newValue()).toHaveText('2');
    });

    await test.step('Open the full diff and close it with Escape', async () => {
      await operateVariableHistoryPage.openFullDiff();
      const dialog = operateVariableHistoryPage.fullDiffDialog;
      await expect(operateVariableHistoryPage.previousValue(dialog)).toHaveText(
        '1',
      );
      await expect(operateVariableHistoryPage.newValue(dialog)).toHaveText('2');
      await page.keyboard.press('Escape');
      await expect(dialog).toBeHidden();
    });

    await test.step('Expand the change of the large variable', async () => {
      await operateVariableHistoryPage.goBack();
      await operateVariableHistoryPage.openHistory('large');
      await expect(operateVariableHistoryPage.changeRows).toHaveCount(1);
      await expect(
        operateVariableHistoryPage.changeCell(0, 'value'),
      ).not.toContainText(LARGE_VALUE.end);
      await operateVariableHistoryPage.expandChange(0);
      await expect(async () => {
        await operateVariableHistoryPage.scrollNewValueToEnd();
        await expect(operateVariableHistoryPage.newValue()).toContainText(
          LARGE_VALUE.end,
          {timeout: 1000},
        );
      }).toPass(defaultAssertionOptions);
    });
  });
});
