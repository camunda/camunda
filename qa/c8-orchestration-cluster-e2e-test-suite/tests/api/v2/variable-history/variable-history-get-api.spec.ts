/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {cancelProcessInstance, deploy} from '../../../../utils/zeebeClient';
import {
  assertBadRequest,
  assertNotFoundRequest,
  assertStatusCode,
  assertUnauthorizedRequest,
  buildUrl,
  jsonHeaders,
} from '../../../../utils/http';
import {defaultAssertionOptions} from '../../../../utils/constants';
import {validateResponse} from '../../../../json-body-assertions';

const SEARCH_ENDPOINT = '/variables/history/search';
const GET_ENDPOINT = '/variables/history/{variableHistoryItemKey}';
// Well-formed but far outside the range of generated keys.
const NON_EXISTENT_KEY = '9999999999999999';

type VariableHistorySearchItem = {
  variableHistoryItemKey: string;
  isTruncated: boolean;
  [field: string]: unknown;
};

/* eslint-disable playwright/expect-expect */
test.describe('Variable History API - get item', () => {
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

  test('Get a history item returns the same fields as the search', async ({
    request,
  }) => {
    let searchItem: VariableHistorySearchItem;

    // given
    await test.step('Find a history item with the search', async () => {
      const deployment = await deploy([
        './resources/user_task_api_test_process.bpmn',
      ]);
      const res = await request.post(buildUrl('/process-instances'), {
        headers: jsonHeaders(),
        data: {
          processDefinitionKey: deployment.processes[0].processDefinitionKey,
          variables: {status: 'new'},
        },
      });
      await assertStatusCode(res, 200);
      processInstanceKey = (await res.json()).processInstanceKey as string;

      await expect(async () => {
        const searchRes = await request.post(buildUrl(SEARCH_ENDPOINT), {
          headers: jsonHeaders(),
          data: {filter: {processInstanceKey}},
        });
        await assertStatusCode(searchRes, 200);
        const items = (await searchRes.json())
          .items as VariableHistorySearchItem[];
        expect(items).toHaveLength(1);
        searchItem = items[0];
      }).toPass(defaultAssertionOptions);
    });

    // when
    const res = await request.get(
      buildUrl(GET_ENDPOINT, {
        variableHistoryItemKey: searchItem!.variableHistoryItemKey,
      }),
      {headers: jsonHeaders()},
    );

    // then
    await assertStatusCode(res, 200);
    await validateResponse(
      {path: GET_ENDPOINT, method: 'GET', status: '200'},
      res,
    );
    const {isTruncated, ...expectedItem} = searchItem!;
    expect(isTruncated).toBe(false);
    expect(await res.json()).toEqual(expectedItem);
  });

  test('Get a history item that does not exist returns 404', async ({
    request,
  }) => {
    // when
    const res = await request.get(
      buildUrl(GET_ENDPOINT, {variableHistoryItemKey: NON_EXISTENT_KEY}),
      {headers: jsonHeaders()},
    );

    // then
    await assertNotFoundRequest(
      res,
      `Variable history item with key '${NON_EXISTENT_KEY}' not found`,
    );
  });

  test('Get a history item with an invalid key returns 400', async ({
    request,
  }) => {
    // when
    const res = await request.get(
      buildUrl(GET_ENDPOINT, {variableHistoryItemKey: 'invalidKey123'}),
      {headers: jsonHeaders()},
    );

    // then
    await assertBadRequest(res, /invalidKey123/);
  });

  test('Get a history item without authentication returns 401', async ({
    request,
  }) => {
    // when
    const res = await request.get(
      buildUrl(GET_ENDPOINT, {variableHistoryItemKey: NON_EXISTENT_KEY}),
      {headers: {'Content-Type': 'application/json'}},
    );

    // then
    await assertUnauthorizedRequest(res);
  });
});
