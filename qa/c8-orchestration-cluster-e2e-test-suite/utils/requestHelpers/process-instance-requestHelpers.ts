/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {APIRequestContext} from 'playwright-core';
import {expect} from '@playwright/test';
import {assertStatusCode, buildUrl, jsonHeaders} from '../http';
import {DEFAULT_PAGE_LIMIT, defaultAssertionOptions} from '../constants';
import {cancelProcessInstance} from '../zeebeClient';
import {sleep} from '../sleep';
import {validateResponse} from 'json-body-assertions';
import {expectBatchState} from './batch-operation-requestHelpers';

export async function getProcessDefinitionKey(
  request: APIRequestContext,
  processDefinitionId: string,
) {
  const res = await request.post(buildUrl('/process-instances'), {
    headers: jsonHeaders(),
    data: {
      processDefinitionId: processDefinitionId,
    },
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {
      path: '/process-instances',
      method: 'POST',
      status: '200',
    },
    res,
  );
  const json = await res.json();
  await cancelProcessInstance(json.processInstanceKey);
  return json.processDefinitionKey;
}

export async function createCancellationBatch(
  request: APIRequestContext,
  numberOfInstances = 3,
  processDefinitionId = 'batch_cancellation_process',
): Promise<string> {
  const processInstanceKeys: string[] = [];
  for (let i = 0; i < numberOfInstances; i++) {
    const startRes = await request.post(buildUrl('/process-instances'), {
      headers: jsonHeaders(),
      data: {
        processDefinitionId: processDefinitionId,
      },
    });
    await assertStatusCode(startRes, 200);
    await validateResponse(
      {
        path: '/process-instances',
        method: 'POST',
        status: '200',
      },
      startRes,
    );
    const startJson = await startRes.json();
    processInstanceKeys.push(String(startJson.processInstanceKey));
  }

  await sleep(7_000);

  const result: Record<string, string> = {};
  await expect(async () => {
    const batchRes = await request.post(
      buildUrl('/process-instances/cancellation'),
      {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: {
              $in: processInstanceKeys,
            },
          },
        },
      },
    );
    await assertStatusCode(batchRes, 200);
    await validateResponse(
      {
        path: '/process-instances/cancellation',
        method: 'POST',
        status: '200',
      },
      batchRes,
    );
    const json = await batchRes.json();
    expect(json).toHaveProperty('batchOperationKey');
    result.batchKey = json.batchOperationKey;
  }).toPass(defaultAssertionOptions);

  return result.batchKey;
}

export async function searchJobKeysForProcessInstance(
  request: APIRequestContext,
  processInstanceKey: string,
  expectedJobCount = 1,
) {
  const localState: Record<string, unknown> = {};
  await expect(async () => {
    const res = await request.post(buildUrl('/jobs/search'), {
      headers: jsonHeaders(),
      data: {
        filter: {
          processInstanceKey: processInstanceKey,
        },
      },
    });

    await assertStatusCode(res, 200);
    await validateResponse(
      {
        path: '/jobs/search',
        method: 'POST',
        status: '200',
      },
      res,
    );
    const json = await res.json();
    // Jobs of parallel tasks are exported independently, so a caller that
    // indexes several keys must wait until all of them are searchable.
    expect(json.page.totalItems).toBeGreaterThanOrEqual(expectedJobCount);
    localState['jobKeys'] = json.items.map(
      (job: {jobKey: number}) => job.jobKey,
    );
  }).toPass(defaultAssertionOptions);
  return localState['jobKeys'] as Array<string>;
}

export async function failJob(
  request: APIRequestContext,
  jobKey: string,
  retries = 0,
  errorMessage = 'Simulated failure',
) {
  const failRes = await request.post(buildUrl(`/jobs/${jobKey}/failure`), {
    headers: jsonHeaders(),
    data: {
      retries: retries,
      errorMessage: errorMessage,
    },
  });
  await assertStatusCode(failRes, 204);
}

export async function throwErrorForJob(
  request: APIRequestContext,
  jobKey: string,
  errorCode: string,
  errorMessage = 'Simulated error',
) {
  const throwRes = await request.post(buildUrl(`/jobs/${jobKey}/error`), {
    headers: jsonHeaders(),
    data: {
      errorCode: errorCode,
      errorMessage: errorMessage,
    },
  });
  await assertStatusCode(throwRes, 204);
}

export async function verifyIncidentsForProcessInstance(
  request: APIRequestContext,
  processInstanceKey: string,
  expectedIncidentCount: number,
) {
  return await expect(async () => {
    const res = await request.post(
      buildUrl(`/process-instances/${processInstanceKey}/incidents/search`),
      {
        headers: jsonHeaders(),
        data: {
          filter: {
            state: 'ACTIVE',
          },
        },
      },
    );
    await assertStatusCode(res, 200);
    await validateResponse(
      {
        path: `/process-instances/{processInstanceKey}/incidents/search`,
        method: 'POST',
        status: '200',
      },
      res,
    );
    const json = await res.json();
    expect(
      json.page.totalItems,
      `Unexpected number of incident items. Found: ${JSON.stringify(json)}`,
    ).toBe(expectedIncidentCount);
  }).toPass(defaultAssertionOptions);
}

export async function expectProcessInstanceCanBeFound(
  request: APIRequestContext,
  processInstanceKey: string,
) {
  await expect(async () => {
    const statusRes = await request.get(
      buildUrl(`/process-instances/${processInstanceKey}`),
      {
        headers: jsonHeaders(),
      },
    );
    await assertStatusCode(statusRes, 200);
    await validateResponse(
      {
        path: '/process-instances/{processInstanceKey}',
        method: 'GET',
        status: '200',
      },
      statusRes,
    );
    const json = await statusRes.json();
    expect(json.processInstanceKey).toBe(processInstanceKey);
  }).toPass({
    intervals: [5_000, 10_000, 15_000, 25_000, 35_000],
    timeout: 180_000,
  });
}

async function countProcessInstances(
  request: APIRequestContext,
  state: string,
): Promise<number> {
  const res = await request.post(buildUrl('/process-instances/search'), {
    headers: jsonHeaders(),
    data: {filter: {state}, page: {limit: 1}},
  });
  await assertStatusCode(res, 200);
  const json = await res.json();
  return json.page.totalItems as number;
}

async function runBatchAndWaitForCompletion(
  request: APIRequestContext,
  endpoint: '/process-instances/cancellation' | '/process-instances/deletion',
  filter: Record<string, unknown>,
): Promise<void> {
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
}

export async function clearAllProcessInstances(
  request: APIRequestContext,
): Promise<void> {
  // Cancel all active instances first.
  if ((await countProcessInstances(request, 'ACTIVE')) > 0) {
    await runBatchAndWaitForCompletion(
      request,
      '/process-instances/cancellation',
      {state: 'ACTIVE'},
    );
  }
  // Cancellation moves instances to TERMINATED; delete each terminal state
  // individually to avoid relying on $or in the search pre-check.
  for (const state of ['COMPLETED', 'TERMINATED']) {
    if ((await countProcessInstances(request, state)) > 0) {
      await runBatchAndWaitForCompletion(
        request,
        '/process-instances/deletion',
        {state},
      );
    }
  }
}

export type ProcessInstanceItem = {
  processInstanceKey: string;
  processDefinitionKey: string;
  processDefinitionId: string;
  state: string;
};

export async function searchProcessInstances(
  request: APIRequestContext,
  filter: Record<string, unknown>,
): Promise<ProcessInstanceItem[]> {
  const res = await request.post(buildUrl('/process-instances/search'), {
    headers: jsonHeaders(),
    data: {filter, page: {limit: DEFAULT_PAGE_LIMIT}},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/process-instances/search', method: 'POST', status: '200'},
    res,
  );
  return ((await res.json()).items ?? []) as ProcessInstanceItem[];
}

export async function expectProcessInstanceCount(
  request: APIRequestContext,
  filter: Record<string, unknown>,
  expectedCount: number,
  assertionOptions = defaultAssertionOptions,
): Promise<void> {
  await expect(async () => {
    expect(await searchProcessInstances(request, filter)).toHaveLength(
      expectedCount,
    );
  }).toPass(assertionOptions);
}

export async function expectProcessState(
  request: APIRequestContext,
  processInstanceKey: string,
  state: string,
  assertionOptions: {
    intervals?: number[];
    timeout?: number;
  } = defaultAssertionOptions,
): Promise<void> {
  await expect(async () => {
    const res = await request.post(buildUrl('/process-instances/search'), {
      headers: jsonHeaders(),
      data: {filter: {processInstanceKey}},
    });
    await assertStatusCode(res, 200);
    const json = await res.json();
    expect(json.items).toHaveLength(1);
    expect(json.items[0].state).toBe(state);
  }).toPass(assertionOptions);
}
