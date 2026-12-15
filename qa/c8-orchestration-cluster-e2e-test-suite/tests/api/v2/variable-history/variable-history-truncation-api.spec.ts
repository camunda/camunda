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
import {defaultAssertionOptions} from '../../../../utils/constants';
import {validateResponse} from '../../../../json-body-assertions';

const SEARCH_ENDPOINT = '/variables/history/search';
const GET_ENDPOINT = '/variables/history/{variableHistoryItemKey}';
const LARGE_TEXT = 'a'.repeat(10_000);
const FULL_VALUE = JSON.stringify(LARGE_TEXT);

type VariableHistoryItem = {
  variableHistoryItemKey: string;
  value: string;
  isTruncated: boolean;
};

test.describe('Variable History API - large values', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    process.env.DATABASE === 'RDBMS',
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158, camunda/pdp-3517-variable-trace#160',
  );

  let processInstanceKey: string | undefined;

  test.afterAll(async () => {
    if (processInstanceKey) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test('Large values are truncated in search and returned in full by get', async ({
    request,
  }) => {
    let truncatedItem: VariableHistoryItem;

    // given
    await test.step('Set a variable longer than 8191 characters', async () => {
      const deployment = await deploy([
        './resources/user_task_api_test_process.bpmn',
      ]);
      const res = await request.post(buildUrl('/process-instances'), {
        headers: jsonHeaders(),
        data: {
          processDefinitionKey: deployment.processes[0].processDefinitionKey,
        },
      });
      await assertStatusCode(res, 200);
      processInstanceKey = (await res.json()).processInstanceKey as string;

      const update = await request.put(
        buildUrl('/element-instances/{elementInstanceKey}/variables', {
          elementInstanceKey: processInstanceKey,
        }),
        {headers: jsonHeaders(), data: {variables: {largeText: LARGE_TEXT}}},
      );
      await assertStatusCode(update, 204);
    });

    // when / then
    await test.step('Search with the default truncateValues', async () => {
      await expect(async () => {
        const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
          headers: jsonHeaders(),
          data: {filter: {processInstanceKey, name: 'largeText'}},
        });
        await assertStatusCode(res, 200);
        await validateResponse(
          {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
          res,
        );
        const items = (await res.json()).items as VariableHistoryItem[];
        expect(items).toHaveLength(1);
        truncatedItem = items[0];
      }).toPass(defaultAssertionOptions);

      expect(truncatedItem!.isTruncated).toBe(true);
      expect(truncatedItem!.value.length).toBeLessThan(FULL_VALUE.length);
      expect(FULL_VALUE.startsWith(truncatedItem!.value)).toBe(true);
    });

    await test.step('Search with truncateValues=false', async () => {
      const res = await request.post(
        buildUrl(SEARCH_ENDPOINT, undefined, {truncateValues: 'false'}),
        {
          headers: jsonHeaders(),
          data: {filter: {processInstanceKey, name: 'largeText'}},
        },
      );
      await assertStatusCode(res, 200);
      await validateResponse(
        {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
        res,
      );
      const items = (await res.json()).items as VariableHistoryItem[];
      expect(items).toHaveLength(1);
      expect(items[0].isTruncated).toBe(false);
      expect(items[0].value).toBe(FULL_VALUE);
    });

    await test.step('Get the history item by key', async () => {
      const res = await request.get(
        buildUrl(GET_ENDPOINT, {
          variableHistoryItemKey: truncatedItem!.variableHistoryItemKey,
        }),
        {headers: jsonHeaders()},
      );
      await assertStatusCode(res, 200);
      await validateResponse(
        {path: GET_ENDPOINT, method: 'GET', status: '200'},
        res,
      );
      expect((await res.json()).value).toBe(FULL_VALUE);
    });
  });
});
