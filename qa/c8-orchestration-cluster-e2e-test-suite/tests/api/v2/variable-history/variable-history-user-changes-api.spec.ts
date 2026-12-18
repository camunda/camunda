/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {cancelProcessInstance, deploy} from '../../../../utils/zeebeClient';
import {assertStatusCode, buildUrl, jsonHeaders} from '../../../../utils/http';
import {DATE_REGEX, defaultAssertionOptions} from '../../../../utils/constants';
import {validateResponse} from '../../../../json-body-assertions';

const SEARCH_ENDPOINT = '/variables/history/search';

type VariableHistoryItem = {
  variableKey: string;
  name: string;
  value: string;
  scopeKey: string;
  operationType: string;
  variableOperationType: string;
  actorType: string;
  actorId: string | null;
  timestamp: string;
};

test.describe('Variable History API - user changes', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    process.env.DATABASE === 'RDBMS',
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158',
  );

  let processDefinitionKey: string;
  let processInstanceKey: string | undefined;

  test.beforeAll(async () => {
    const deployment = await deploy([
      './resources/user_task_api_test_process.bpmn',
    ]);
    processDefinitionKey = deployment.processes[0].processDefinitionKey;
  });

  test.afterAll(async () => {
    if (processInstanceKey) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test("A user's variable changes are recorded", async ({request}) => {
    // given
    await test.step('Create a process instance with amount = 1', async () => {
      const res = await request.post(buildUrl('/process-instances'), {
        headers: jsonHeaders(),
        data: {processDefinitionKey, variables: {amount: 1}},
      });
      await assertStatusCode(res, 200);
      processInstanceKey = (await res.json()).processInstanceKey as string;
    });

    // when
    await test.step('Set amount = 2', async () => {
      const res = await request.put(
        buildUrl('/element-instances/{elementInstanceKey}/variables', {
          elementInstanceKey: processInstanceKey!,
        }),
        {headers: jsonHeaders(), data: {variables: {amount: 2}}},
      );
      await assertStatusCode(res, 204);
    });

    // then
    await test.step('Search the history of the process instance', async () => {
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
        const items = (await res.json()).items as VariableHistoryItem[];
        expect(items).toHaveLength(2);

        const [created, updated] = items;
        expect(created).toMatchObject({
          name: 'amount',
          value: '1',
          operationType: 'CREATE',
          variableOperationType: 'PROCESS_INSTANCE_CREATION',
        });
        expect(updated).toMatchObject({
          name: 'amount',
          variableKey: created.variableKey,
          value: '2',
          operationType: 'UPDATE',
          variableOperationType: 'API',
        });
        for (const item of items) {
          expect(item).toMatchObject({
            actorType: 'USER',
            actorId: 'demo',
            scopeKey: processInstanceKey,
          });
          expect(item.timestamp).toMatch(DATE_REGEX);
        }
      }).toPass(defaultAssertionOptions);
    });
  });
});
