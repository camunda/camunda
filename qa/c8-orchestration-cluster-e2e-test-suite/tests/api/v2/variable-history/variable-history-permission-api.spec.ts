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
  assertForbiddenRequest,
  assertStatusCode,
  buildUrl,
  encode,
  jsonHeaders,
} from '../../../../utils/http';
import {defaultAssertionOptions} from '../../../../utils/constants';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {validateResponse} from '../../../../json-body-assertions';
import {createUser} from '@requestHelpers';

const SEARCH_ENDPOINT = '/variables/history/search';
const GET_ENDPOINT = '/variables/history/{variableHistoryItemKey}';
const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform operation 'READ_PROCESS_INSTANCE' on resource 'PROCESS_DEFINITION'";

test.describe('Variable History API - permissions', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    process.env.DATABASE === 'RDBMS',
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158, camunda/pdp-3517-variable-trace#160',
  );

  let processInstanceKey: string;
  let historyItemKey: string;
  let username: string;
  let userToken: string;

  test.beforeAll(async ({request}) => {
    const deployment = await deploy([
      './resources/user_task_api_test_process.bpmn',
    ]);
    const res = await request.post(buildUrl('/process-instances'), {
      headers: jsonHeaders(),
      data: {
        processDefinitionKey: deployment.processes[0].processDefinitionKey,
        variables: {amount: 1},
      },
    });
    await assertStatusCode(res, 200);
    processInstanceKey = (await res.json()).processInstanceKey as string;

    const update = await request.put(
      buildUrl('/element-instances/{elementInstanceKey}/variables', {
        elementInstanceKey: processInstanceKey,
      }),
      {headers: jsonHeaders(), data: {variables: {amount: 2}}},
    );
    await assertStatusCode(update, 204);

    await expect(async () => {
      const searchRes = await request.post(buildUrl(SEARCH_ENDPOINT), {
        headers: jsonHeaders(),
        data: {filter: {processInstanceKey}},
      });
      await assertStatusCode(searchRes, 200);
      const items = (await searchRes.json()).items;
      expect(items).toHaveLength(2);
      historyItemKey = items[0].variableHistoryItemKey;
    }).toPass(defaultAssertionOptions);

    const user = await createUser(request);
    username = user.username;
    userToken = encode(`${user.username}:${user.password}`);
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(request, [username]);
    await cancelProcessInstance(processInstanceKey);
  });

  test('Search without READ_PROCESS_INSTANCE returns no entries', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
        headers: jsonHeaders(userToken),
        data: {filter: {processInstanceKey}},
      });

      // then
      await assertStatusCode(res, 200);
      await validateResponse(
        {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
        res,
      );
      const body = await res.json();
      expect(body.items).toEqual([]);
      expect(body.page.totalItems).toBe(0);
    }).toPass(defaultAssertionOptions);
  });

  test('Get without READ_PROCESS_INSTANCE is forbidden', async ({request}) => {
    await expect(async () => {
      // when
      const res = await request.get(
        buildUrl(GET_ENDPOINT, {variableHistoryItemKey: historyItemKey}),
        {headers: jsonHeaders(userToken)},
      );

      // then
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('A user with access still sees the entries', async ({request}) => {
    // when
    const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
      headers: jsonHeaders(),
      data: {filter: {processInstanceKey}},
    });

    // then
    await assertStatusCode(res, 200);
    const items = (await res.json()).items;
    expect(items).toHaveLength(2);
    expect(items.map((item: {value: string}) => item.value)).toEqual([
      '1',
      '2',
    ]);
  });
});
