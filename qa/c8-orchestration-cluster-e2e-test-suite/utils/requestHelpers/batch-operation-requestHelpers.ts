/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {APIRequestContext, APIResponse, expect} from '@playwright/test';
import {assertStatusCode, buildUrl, jsonHeaders} from 'utils/http';
import {
  createCancellationBatch,
  expectProcessInstanceCount,
} from './process-instance-requestHelpers';
import {
  DEFAULT_PAGE_LIMIT,
  defaultAssertionOptions,
  extendedAssertionOptions,
} from 'utils/constants';
import {validateResponse} from 'json-body-assertions';

export async function cancelBatchOperation(
  request: APIRequestContext,
  batchOperationKey: string,
  expectedStatusCode = 204,
) {
  const result: Record<string, APIResponse> = {};
  await expect(async () => {
    const res = await request.post(
      buildUrl('/batch-operations/{batchOperationKey}/cancellation', {
        batchOperationKey,
      }),
      {
        headers: jsonHeaders(),
      },
    );
    result.response = res;
    await assertStatusCode(res, expectedStatusCode);
  }).toPass(batchOperationLifecycleOptions);
  return result.response as APIResponse;
}

// A new batch can take minutes to become visible to suspend/resume (404 until
// then) on a loaded cluster, and several batches in one spec stretch it further.
const batchOperationLifecycleOptions = {
  intervals: [5_000, 10_000, 10_000, 15_000, 20_000, 30_000, 45_000],
  timeout: 240_000,
};

export async function suspendBatchOperation(
  request: APIRequestContext,
  batchOperationKey: string,
  expectedStatusCode = 204,
) {
  const result: Record<string, unknown> = {};
  await expect(async () => {
    const res = await request.post(
      buildUrl('/batch-operations/{batchOperationKey}/suspension', {
        batchOperationKey,
      }),
      {
        headers: jsonHeaders(),
      },
    );
    result.response = res;
    await assertStatusCode(res, expectedStatusCode);
  }).toPass(batchOperationLifecycleOptions);
  return result.response as APIResponse;
}

export async function resumeBatchOperation(
  request: APIRequestContext,
  batchOperationKey: string,
  expectedStatusCode = 204,
) {
  const result: Record<string, unknown> = {};
  await expect(async () => {
    const res = await request.post(
      buildUrl('/batch-operations/{batchOperationKey}/resumption', {
        batchOperationKey,
      }),
      {
        headers: jsonHeaders(),
      },
    );
    result.response = res;
    await assertStatusCode(res, expectedStatusCode);
  }).toPass(batchOperationLifecycleOptions);
  return result.response as APIResponse;
}

export async function createCompletedBatchOperation(
  request: APIRequestContext,
  processDefinitionId?: string,
) {
  const key = processDefinitionId
    ? await createCancellationBatch(request, undefined, processDefinitionId)
    : await createCancellationBatch(request);

  await expect(async () => {
    const res = await request.get(
      buildUrl('/batch-operations/{batchOperationKey}', {
        batchOperationKey: key,
      }),
      {
        headers: jsonHeaders(),
      },
    );
    await assertStatusCode(res, 200);
    await validateResponse(
      {
        path: '/batch-operations/{batchOperationKey}',
        method: 'GET',
        status: '200',
      },
      res,
    );
    const json = await res.json();
    expect(json.state).toBe('COMPLETED');
  }).toPass({
    intervals: [5_000, 10_000, 10_000, 15_000, 20_000],
    timeout: 90_000,
  });

  return key;
}

/**
 * Reads a batch's state from the engine, without asserting on it.
 *
 * expectBatchState() polls until a state matches and fails the test otherwise;
 * this is for callers that need to branch on whatever the state currently is.
 */
export async function getBatchOperationState(
  request: APIRequestContext,
  batchOperationKey: string,
): Promise<string> {
  const res = await request.get(
    buildUrl('/batch-operations/{batchOperationKey}', {batchOperationKey}),
    {headers: jsonHeaders()},
  );
  await assertStatusCode(res, 200);
  const body = await res.json();
  return body.state as string;
}

export async function expectBatchState(
  request: APIRequestContext,
  batchOperationKey: string,
  expectedState: string,
) {
  await expect(async () => {
    const statusRes = await request.get(
      buildUrl('/batch-operations/{batchOperationKey}', {batchOperationKey}),
      {
        headers: jsonHeaders(),
      },
    );
    await assertStatusCode(statusRes, 200);
    await validateResponse(
      {
        path: '/batch-operations/{batchOperationKey}',
        method: 'GET',
        status: '200',
      },
      statusRes,
    );
    const body = await statusRes.json();
    expect(body.state).toBe(expectedState);
  }).toPass({
    intervals: [5_000, 10_000, 15_000, 25_000, 35_000],
    timeout: 120_000,
  });
}

export async function runBatchAndWaitForCompletion(
  request: APIRequestContext,
  endpoint:
    | '/process-instances/cancellation'
    | '/process-instances/deletion'
    | '/process-instances/suspension'
    | '/process-instances/resumption',
  filter: Record<string, unknown>,
): Promise<string> {
  const res = await request.post(buildUrl(endpoint), {
    headers: jsonHeaders(),
    data: {filter},
  });

  await assertStatusCode(res, 200);
  await validateResponse(
    {
      path: endpoint,
      method: 'POST',
      status: '200',
    },
    res,
  );
  const json = await res.json();
  const batchKey = json.batchOperationKey;

  await expectBatchState(request, batchKey, 'COMPLETED');
  return batchKey;
}

export type ProcessInstanceBatchPath =
  | '/process-instances/cancellation'
  | '/process-instances/suspension'
  | '/process-instances/resumption'
  | '/process-instances/incident-resolution'
  | '/process-instances/migration'
  | '/process-instances/modification';

/**
 * Starts a process instance batch and waits until it has exactly
 * `expectedItems` items, all `COMPLETED`. Returns the batch key.
 *
 * The batch's own state is aggregated per partition, so `COMPLETED` there does
 * not show that every item succeeded; the item search does.
 */
export async function runBatchAndExpectItemsCompleted(
  request: APIRequestContext,
  path: ProcessInstanceBatchPath,
  body: Record<string, unknown>,
  expectedItems: number,
): Promise<string> {
  const res = await request.post(buildUrl(path), {
    headers: jsonHeaders(),
    data: body,
  });
  await assertStatusCode(res, 200);
  await validateResponse({path, method: 'POST', status: '200'}, res);
  const batchOperationKey = String((await res.json()).batchOperationKey);
  await expect(async () => {
    const items = await request.post(
      buildUrl('/batch-operation-items/search'),
      {
        headers: jsonHeaders(),
        data: {filter: {batchOperationKey}},
      },
    );
    await assertStatusCode(items, 200);
    const states = ((await items.json()).items ?? []).map(
      (item: {state: string}) => item.state,
    );
    expect(states).toEqual(Array(expectedItems).fill('COMPLETED'));
  }).toPass(batchOperationLifecycleOptions);
  return batchOperationKey;
}

export async function runProcessInstanceBatch(
  request: APIRequestContext,
  path: '/process-instances/suspension' | '/process-instances/resumption',
  processDefinitionId: string,
  sourceState: string,
  targetState: string,
  count: number,
) {
  await expectProcessInstanceCount(
    request,
    {processDefinitionId, state: sourceState},
    count,
    extendedAssertionOptions,
  );
  const batchOperationKey = await runBatchAndWaitForCompletion(request, path, {
    processDefinitionId,
  });
  await expect(async () => {
    const result = await request.get(
      buildUrl('/batch-operations/{batchOperationKey}', {batchOperationKey}),
      {headers: jsonHeaders()},
    );
    await assertStatusCode(result, 200);
    const batch = await result.json();
    expect(batch.operationsTotalCount).toBe(count);
    expect(batch.operationsCompletedCount).toBe(count);
    expect(batch.operationsFailedCount).toBe(0);
  }).toPass(extendedAssertionOptions);
  await expectProcessInstanceCount(
    request,
    {processDefinitionId, state: targetState},
    count,
    extendedAssertionOptions,
  );
}

// Post-migration user-task search waits for the secondary-storage indexer to
// reflect the migrated elementId. Used as the second phase after
// searchElementInstanceByElementIdAndState confirms the engine already moved
// the token, so the pipeline is partially warm and 120s is sufficient.
export const postMigrationAssertionOptions = {
  intervals: [5_000, 10_000, 15_000, 20_000, 25_000, 25_000],
  timeout: 120_000,
};

export const notFoundDetail = (key: string) =>
  `Command 'SUSPEND' rejected with code 'NOT_FOUND': Expected to suspend a batch operation with key '${key}', but no such batch operation was found`;

export async function findCompletedBatchKey(
  request: APIRequestContext,
): Promise<string> {
  const result: {batchKey?: string} = {};
  await expect(async () => {
    const res = await request.post(buildUrl('/batch-operations/search'), {
      headers: jsonHeaders(),
      data: {
        filter: {
          state: 'COMPLETED',
          operationType: 'CANCEL_PROCESS_INSTANCE',
        },
        sort: [{field: 'startDate', order: 'DESC'}],
        page: {from: 0, limit: 1},
      },
    });
    await assertStatusCode(res, 200);
    await validateResponse(
      {
        path: '/batch-operations/search',
        method: 'POST',
        status: '200',
      },
      res,
    );
    const body = await res.json();
    expect(body.items?.length).toBeGreaterThanOrEqual(1);
    expect(body.items[0].batchOperationKey).toBeDefined();
    result.batchKey = String(body.items[0].batchOperationKey);
  }).toPass(defaultAssertionOptions);
  if (result.batchKey === undefined) {
    throw new Error(
      'Expected to find a completed batch operation key, but none was returned.',
    );
  }
  return result.batchKey;
}

/**
 * The batch that acted on this item. Identifying a batch by what it touched
 * survives a UI helper that retries its interaction, where watching for the
 * request can catch an attempt that never submitted.
 */
export async function batchOperationKeyForItem(
  request: APIRequestContext,
  itemKey: string,
  assertionOptions = defaultAssertionOptions,
): Promise<string> {
  let batchOperationKey = '';
  await expect(async () => {
    const res = await request.post(buildUrl('/batch-operation-items/search'), {
      headers: jsonHeaders(),
      data: {filter: {itemKey}},
    });
    await assertStatusCode(res, 200);
    const items: Array<{batchOperationKey: string}> =
      (await res.json()).items ?? [];
    expect(items.length).toBeGreaterThan(0);
    batchOperationKey = String(items[0]!.batchOperationKey);
  }).toPass(assertionOptions);
  return batchOperationKey;
}

/**
 * Waits until the batch holds exactly `itemKeys`, every item `COMPLETED`. The
 * batch key answers 404 until every partition has acknowledged the batch, and
 * its own state is aggregated per partition, so only the item search shows
 * which instances it covered and that each of them succeeded.
 */
export async function expectBatchItemsCompleted(
  request: APIRequestContext,
  batchOperationKey: string,
  itemKeys: string[],
): Promise<void> {
  await expect(async () => {
    const res = await request.post(buildUrl('/batch-operation-items/search'), {
      headers: jsonHeaders(),
      data: {filter: {batchOperationKey}, page: {limit: DEFAULT_PAGE_LIMIT}},
    });
    await assertStatusCode(res, 200);
    const items: Array<{itemKey: string; state: string}> =
      (await res.json()).items ?? [];
    expect(items.map((item) => item.itemKey).sort()).toEqual(
      [...itemKeys].sort(),
    );
    expect(items.map((item) => item.state)).toEqual(
      Array(itemKeys.length).fill('COMPLETED'),
    );
  }).toPass(batchOperationLifecycleOptions);
}
