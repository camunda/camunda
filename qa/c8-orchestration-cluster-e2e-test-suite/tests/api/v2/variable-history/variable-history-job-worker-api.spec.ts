/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {
  cancelProcessInstance,
  deployWithSubstitutions,
} from '../../../../utils/zeebeClient';
import {assertStatusCode, buildUrl, jsonHeaders} from '../../../../utils/http';
import {
  defaultAssertionOptions,
  uniquePrefixedId,
} from '../../../../utils/constants';
import {validateResponse} from '../../../../json-body-assertions';
import {
  activateSingleJob,
  completeJob,
  expectVariableValue,
} from '@requestHelpers';

const SEARCH_ENDPOINT = '/variables/history/search';
const RESOURCE_PATH = './resources/variable_history_job_worker_process.bpmn';
const JOB_TYPE_PLACEHOLDER = 'variable-history-job-worker';
// Set after the job, so it reaches the history after any entry for `total`.
const CHECKPOINT = 'historyCheckpoint';

type VariableHistoryItem = {
  name: string;
  value: string;
  elementId: string | null;
  operationType: string;
  variableOperationType: string;
  actorType: string;
  actorId: string | null;
};

test.describe('Variable History API - job worker changes', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    process.env.DATABASE === 'RDBMS',
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158',
  );

  let processInstanceKey: string | undefined;

  test.afterAll(async () => {
    if (processInstanceKey) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test('Job worker changes are recorded, engine mappings are not', async ({
    request,
  }) => {
    const jobType = uniquePrefixedId(JOB_TYPE_PLACEHOLDER);

    // given
    await test.step('Start an instance without amount', async () => {
      const deployment = await deployWithSubstitutions(RESOURCE_PATH, {
        [JOB_TYPE_PLACEHOLDER]: jobType,
      });
      const res = await request.post(buildUrl('/process-instances'), {
        headers: jsonHeaders(),
        data: {
          processDefinitionKey: deployment.processes[0].processDefinitionKey,
        },
      });
      await assertStatusCode(res, 200);
      processInstanceKey = (await res.json()).processInstanceKey as string;
    });

    // when
    await test.step('Complete the job with amount = 5', async () => {
      const jobKey = await activateSingleJob(
        request,
        jobType,
        processInstanceKey!,
      );
      await completeJob(request, jobKey, {amount: 5});
      await expectVariableValue(
        request,
        {processInstanceKey: processInstanceKey!, name: 'total'},
        '10',
      );
    });

    await test.step('Set a checkpoint variable after the job', async () => {
      const res = await request.put(
        buildUrl('/element-instances/{elementInstanceKey}/variables', {
          elementInstanceKey: processInstanceKey!,
        }),
        {headers: jsonHeaders(), data: {variables: {[CHECKPOINT]: true}}},
      );
      await assertStatusCode(res, 204);
    });

    // then
    await test.step('Search the history of the process instance', async () => {
      let items: VariableHistoryItem[] = [];
      await expect(async () => {
        const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
          headers: jsonHeaders(),
          data: {filter: {processInstanceKey}},
        });
        await assertStatusCode(res, 200);
        await validateResponse(
          {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
          res,
        );
        items = (await res.json()).items as VariableHistoryItem[];
        expect(items.map((item) => item.name)).toContain(CHECKPOINT);
      }).toPass(defaultAssertionOptions);

      expect(items.filter((item) => item.name === 'amount')).toEqual([
        expect.objectContaining({
          value: '5',
          elementId: 'variable_history_service_task',
          operationType: 'CREATE',
          variableOperationType: 'JOB_COMPLETION',
          actorType: 'USER',
          actorId: 'demo',
        }),
      ]);
      expect(items.filter((item) => item.name === 'total')).toEqual([]);
    });
  });
});
