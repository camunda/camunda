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
  expectVariableValue,
  setVariablesViaApi,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';

test.describe('Variable History - earlier changes not recorded', () => {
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

  test('Mark changes that were made before the recorded ones', async ({
    request,
    operateVariableHistoryPage,
  }) => {
    await test.step('Edit total after the output mapping created it', async () => {
      processInstanceKey = await createProcessInstanceWithVariables(
        request,
        PROCESS_ID,
        {amount: 1},
      );
      await expectVariableValue(
        request,
        {processInstanceKey, name: 'total'},
        '2',
      );
      await setVariablesViaApi(request, processInstanceKey, {total: 5});
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'total'},
        1,
      );
    });

    await test.step('Create note and edit it', async () => {
      await setVariablesViaApi(request, processInstanceKey, {note: 'first'});
      await setVariablesViaApi(request, processInstanceKey, {note: 'second'});
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'note'},
        2,
      );
      await expectVariableListed(request, {processInstanceKey, name: 'note'});
    });

    await test.step('The history of total shows the notice', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateVariableHistoryPage.openHistory('total');
      await expect(operateVariableHistoryPage.changeRows).toHaveCount(1);
      expect(await operateVariableHistoryPage.gapNoticePosition()).toBe(
        'below',
      );
      await operateVariableHistoryPage.toggleSort();
      await expect(operateVariableHistoryPage.sortButton).toHaveAccessibleName(
        'Sort by time, currently oldest first',
      );
      expect(await operateVariableHistoryPage.gapNoticePosition()).toBe(
        'above',
      );
    });

    await test.step('The history of note has no notice', async () => {
      await operateVariableHistoryPage.goBack();
      await operateVariableHistoryPage.openHistory('note');
      await expect(operateVariableHistoryPage.sortButton).toHaveAccessibleName(
        'Sort by time, currently latest first',
      );
      await expect(operateVariableHistoryPage.changeRows).toHaveCount(2);
      await expect(operateVariableHistoryPage.gapNotice).toBeHidden();
      await operateVariableHistoryPage.toggleSort();
      await expect(operateVariableHistoryPage.sortButton).toHaveAccessibleName(
        'Sort by time, currently oldest first',
      );
      await expect(operateVariableHistoryPage.changeRows).toHaveCount(2);
      await expect(operateVariableHistoryPage.gapNotice).toBeHidden();
    });
  });
});
