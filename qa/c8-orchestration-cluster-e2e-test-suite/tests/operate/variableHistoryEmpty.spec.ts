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
  setVariablesViaApi,
} from '@requestHelpers';

const PROCESS_ID = 'variable_history_operate_process';
const EMPTY_DESCRIPTION =
  "This cluster hasn't recorded any changes to this variable. It doesn't list changes made before recording started or by sources it doesn't record.";

test.describe('Variable History - empty history', () => {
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
    try {
      await captureScreenshot(page, testInfo);
      await captureFailureVideo(page, testInfo);
    } finally {
      if (processInstanceKey) {
        await cancelProcessInstance(processInstanceKey);
        processInstanceKey = '';
      }
    }
  });

  test('Show an empty history for a variable only the engine changed', async ({
    request,
    operateVariableHistoryPage,
  }) => {
    await test.step('Create total through an output mapping', async () => {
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
    });

    await test.step('Wait until a later user change is in the history', async () => {
      // The history index has one shard (the default), so once this later
      // change is searchable a change to total would be searchable too.
      await setVariablesViaApi(request, processInstanceKey, {marker: 'set'});
      await expectVariableHistoryCount(
        request,
        {processInstanceKey, name: 'marker'},
        1,
      );
    });

    await test.step('Open the history of total', async () => {
      await operateVariableHistoryPage.gotoProcessInstance(processInstanceKey);
      await operateVariableHistoryPage.openHistory('total');
      await expect(operateVariableHistoryPage.emptyHeading).toBeVisible();
      await expect(operateVariableHistoryPage.emptyDescription).toBeVisible();
      await expect(operateVariableHistoryPage.emptyDescription).toHaveText(
        EMPTY_DESCRIPTION,
      );
      await expect(
        operateVariableHistoryPage.panel.getByRole('table'),
      ).toHaveCount(0);
    });
  });
});
