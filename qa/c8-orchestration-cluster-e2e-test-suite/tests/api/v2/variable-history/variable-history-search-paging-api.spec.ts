/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test, type APIRequestContext} from '@playwright/test';
import {cancelProcessInstance, deploy} from '../../../../utils/zeebeClient';
import {
  assertBadRequest,
  assertStatusCode,
  buildUrl,
  jsonHeaders,
} from '../../../../utils/http';
import {defaultAssertionOptions} from '../../../../utils/constants';
import {validateResponse} from '../../../../json-body-assertions';

const SEARCH_ENDPOINT = '/variables/history/search';
const UPDATES = 5;
const TOTAL_ITEMS = UPDATES + 1;
const PAGE_LIMIT = 2;

type SearchPage = {
  items: {variableHistoryItemKey: string}[];
  page: {totalItems: number; endCursor: string | null};
};

/* eslint-disable playwright/expect-expect */
test.describe('Variable History API - search paging', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    process.env.DATABASE === 'RDBMS',
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158',
  );

  let processInstanceKey: string;
  let allKeys: string[];

  async function searchPage(
    request: APIRequestContext,
    page: Record<string, unknown>,
  ): Promise<SearchPage> {
    const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
      headers: jsonHeaders(),
      data: {filter: {processInstanceKey}, page},
    });
    await assertStatusCode(res, 200);
    await validateResponse(
      {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
      res,
    );
    return (await res.json()) as SearchPage;
  }

  test.beforeAll(async ({request}) => {
    const deployment = await deploy([
      './resources/user_task_api_test_process.bpmn',
    ]);
    const res = await request.post(buildUrl('/process-instances'), {
      headers: jsonHeaders(),
      data: {
        processDefinitionKey: deployment.processes[0].processDefinitionKey,
        variables: {counter: 0},
      },
    });
    await assertStatusCode(res, 200);
    processInstanceKey = (await res.json()).processInstanceKey as string;

    for (let counter = 1; counter <= UPDATES; counter++) {
      const update = await request.put(
        buildUrl('/element-instances/{elementInstanceKey}/variables', {
          elementInstanceKey: processInstanceKey,
        }),
        {headers: jsonHeaders(), data: {variables: {counter}}},
      );
      await assertStatusCode(update, 204);
    }

    await expect(async () => {
      const result = await searchPage(request, {limit: 100});
      expect(result.page.totalItems).toBe(TOTAL_ITEMS);
      allKeys = result.items.map((item) => item.variableHistoryItemKey);
    }).toPass(defaultAssertionOptions);
    expect(new Set(allKeys).size).toBe(TOTAL_ITEMS);

    const sortedKeys = [...allKeys].sort((a, b) =>
      BigInt(a) < BigInt(b) ? -1 : BigInt(a) > BigInt(b) ? 1 : 0,
    );
    expect(allKeys).toEqual(sortedKeys);
  });

  test.afterAll(async () => {
    await cancelProcessInstance(processInstanceKey);
  });

  test('Paging with from returns every change once, in key order', async ({
    request,
  }) => {
    const keys: string[] = [];
    for (let from = 0; from < TOTAL_ITEMS; from += PAGE_LIMIT) {
      const result = await searchPage(request, {from, limit: PAGE_LIMIT});
      expect(result.page.totalItems).toBe(TOTAL_ITEMS);
      expect(result.items).toHaveLength(PAGE_LIMIT);
      keys.push(...result.items.map((item) => item.variableHistoryItemKey));
    }

    expect(keys).toEqual(allKeys);
  });

  test('Paging with after returns every change once, in key order', async ({
    request,
  }) => {
    let result = await searchPage(request, {limit: PAGE_LIMIT});
    expect(result.items).toHaveLength(PAGE_LIMIT);
    const keys = result.items.map((item) => item.variableHistoryItemKey);
    for (let page = 1; page < TOTAL_ITEMS / PAGE_LIMIT; page++) {
      result = await searchPage(request, {
        limit: PAGE_LIMIT,
        after: result.page.endCursor,
      });
      expect(result.page.totalItems).toBe(TOTAL_ITEMS);
      expect(result.items).toHaveLength(PAGE_LIMIT);
      keys.push(...result.items.map((item) => item.variableHistoryItemKey));
    }
    const pageAfterLast = await searchPage(request, {
      limit: PAGE_LIMIT,
      after: result.page.endCursor,
    });

    expect(keys).toEqual(allKeys);
    expect(pageAfterLast.items).toEqual([]);
  });

  test('Sending from and after together is rejected', async ({request}) => {
    const firstPage = await searchPage(request, {limit: PAGE_LIMIT});

    const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
      headers: jsonHeaders(),
      data: {
        filter: {processInstanceKey},
        page: {from: 0, after: firstPage.page.endCursor, limit: PAGE_LIMIT},
      },
    });

    await assertBadRequest(
      res,
      'Only one of [from, after, before] is allowed.',
    );
  });
});
