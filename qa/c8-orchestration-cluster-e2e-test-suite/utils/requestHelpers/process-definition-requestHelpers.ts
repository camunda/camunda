/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {
  expect,
  type APIRequestContext,
  type APIResponse,
} from '@playwright/test';
import {assertStatusCode, buildUrl, jsonHeaders} from '../http';
import {
  cancelProcessInstance,
  createSingleInstance,
  deployWithSubstitutions,
} from '../zeebeClient';
import {JSONDoc} from '@camunda8/sdk/dist/zeebe/types';
import {sleep} from '../sleep';
import {
  defaultAssertionOptions,
  extendedAssertionOptions,
  uniquePrefixedId,
} from '../constants';
import {validateResponse} from 'json-body-assertions';
import {deleteResource} from './resource-requestHelpers';
import {expectProcessInstanceCount} from './process-instance-requestHelpers';

const PROCESS_DEFINITION_SEARCH_ENDPOINT = '/process-definitions/search';

export type ProcessDefinitionState =
  'ACTIVE' | 'DRAINING' | 'DELETED' | 'SUSPENDED';

export type ProcessDefinitionItem = {
  processDefinitionKey: string;
  processDefinitionId: string;
  version: number;
  state: ProcessDefinitionState;
};

export function searchProcessDefinitions(
  request: APIRequestContext,
  body: Record<string, unknown>,
): Promise<APIResponse> {
  return request.post(buildUrl(PROCESS_DEFINITION_SEARCH_ENDPOINT), {
    headers: jsonHeaders(),
    data: body,
  });
}

export async function searchProcessDefinitionItems(
  request: APIRequestContext,
  body: Record<string, unknown>,
): Promise<ProcessDefinitionItem[]> {
  const res = await searchProcessDefinitions(request, body);
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: PROCESS_DEFINITION_SEARCH_ENDPOINT, method: 'POST', status: '200'},
    res,
  );
  return ((await res.json()).items ?? []) as ProcessDefinitionItem[];
}

/**
 * Polls until the definition reports `expectedState`. `DRAINING` is only
 * observable while an instance still runs, so callers must start one before
 * deleting; `extendedAssertionOptions` suits the terminal `DELETED`, written
 * only once every partition has reported `FULLY_DELETED`.
 */
export async function expectProcessDefinitionState(
  request: APIRequestContext,
  processDefinitionKey: string,
  expectedState: ProcessDefinitionState,
  assertionOptions = defaultAssertionOptions,
): Promise<void> {
  await expect(async () => {
    const items = await searchProcessDefinitionItems(request, {
      filter: {processDefinitionKey},
    });
    expect(items).toHaveLength(1);
    expect(items[0]!.state).toBe(expectedState);
  }).toPass(assertionOptions);
}

export async function expectProcessDefinitionDeleted(
  request: APIRequestContext,
  processDefinitionKey: string,
): Promise<void> {
  await expectProcessDefinitionState(
    request,
    processDefinitionKey,
    'DELETED',
    extendedAssertionOptions,
  );
}

/**
 * Terminal state for a deletion with `deleteHistory: true`: the `DELETED`
 * record other deletions leave behind is itself purged, so waiting for
 * `DELETED` would only ever pass by catching the state before the purge.
 */
export async function expectProcessDefinitionPurged(
  request: APIRequestContext,
  processDefinitionKey: string,
): Promise<void> {
  await expect(async () => {
    const items = await searchProcessDefinitionItems(request, {
      filter: {processDefinitionKey},
    });
    expect(items).toHaveLength(0);
  }).toPass(extendedAssertionOptions);
}

/**
 * Returns the raw response — the same request answers 200, 404 and 409
 * depending on the definition's state.
 */
export function deleteProcessDefinition(
  request: APIRequestContext,
  processDefinitionKey: string,
  deleteHistory = false,
): Promise<APIResponse> {
  return deleteResource(request, processDefinitionKey, {data: {deleteHistory}});
}

/**
 * Deletes a definition with a running instance and waits until it is
 * observably `DRAINING`. Waiting is not cosmetic: deletion is distributed per
 * partition, so a request right after the 200 can still be served by a
 * partition that has not applied the new state.
 */
export async function drainProcessDefinition(
  request: APIRequestContext,
  processDefinitionKey: string,
  deleteHistory = false,
): Promise<void> {
  await assertStatusCode(
    await deleteProcessDefinition(request, processDefinitionKey, deleteHistory),
    200,
  );
  await expectProcessDefinitionState(request, processDefinitionKey, 'DRAINING');
}

/**
 * Starts an instance of a specific version, retrying while the create is
 * rejected `NOT_FOUND`.
 *
 * A deployment reaches the partitions asynchronously, so a create issued right
 * after one can land on a partition that has not applied it yet and be refused
 * as if the definition did not exist. Only that rejection is retried — a
 * `NOT_FOUND` from a definition already deleted would surface once the budget
 * runs out, and every other rejection is raised immediately.
 */
export async function createInstanceOnceDeployed(
  processDefinitionId: string,
  processDefinitionVersion: number,
  variables?: JSONDoc,
) {
  const deadline = Date.now() + 30_000;
  for (;;) {
    try {
      return await createSingleInstance(
        processDefinitionId,
        processDefinitionVersion,
        variables,
      );
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      if (!message.includes('NOT_FOUND') || Date.now() > deadline) {
        throw error;
      }
      await sleep(500);
    }
  }
}

export async function deployProcessModel(
  modelId: string,
  substitutions: Record<string, string> = {},
) {
  const processDefinitionId = uniquePrefixedId(modelId);
  await deployWithSubstitutions(`./resources/${modelId}.bpmn`, {
    [modelId]: processDefinitionId,
    ...substitutions,
  });
  return processDefinitionId;
}

/**
 * Process id and job type are substituted together so a parallel worker's poller
 * cannot activate another test's job.
 */
export async function deployServiceTaskProcess(
  processDefinitionId: string,
  jobType: string,
) {
  const deployment = await deployWithSubstitutions(
    './resources/simpleServiceTaskProcess.bpmn',
    {
      'id="simpleServiceTaskProcess"': `id="${processDefinitionId}"`,
      'type="task"': `type="${jobType}"`,
    },
  );
  return deployment.processes[0];
}

/** Leaving the child's job unworked keeps the child instance alive. */
export async function deployCallActivityPair(prefix: string) {
  const childId = `${prefix}-child`;
  const parentId = `${prefix}-parent`;
  const childJobType = `${prefix}-child-job`;
  const child = await deployWithSubstitutions(
    './resources/childProcess_v_1.bpmn',
    {
      'id="childProcess"': `id="${childId}"`,
      'name="childProcess"': `name="${childId}"`,
      'type="Task"': `type="${childJobType}"`,
    },
  );
  const parent = await deployWithSubstitutions(
    './resources/callActivityParentProcess.bpmn',
    {
      'id="callActivityParentProcess"': `id="${parentId}"`,
      'name="callActivityParentProcess"': `name="${parentId}"`,
      'processId="childProcess"': `processId="${childId}"`,
    },
  );
  return {
    parentId,
    childId,
    childJobType,
    parent: parent.processes[0],
    child: child.processes[0],
  };
}

/** The correlation key is rewritten to read a `corrId` start variable. */
export async function deployMessageCatchProcess(
  processDefinitionId: string,
  messageName: string,
) {
  const deployment = await deployWithSubstitutions(
    './resources/messageCatchEvent1.bpmn',
    {
      messageCatchEvent1: processDefinitionId,
      'name="Message_143t419"': `name="${messageName}"`,
      'correlationKey="=143419"': 'correlationKey="=corrId"',
    },
  );
  return deployment.processes[0];
}

const USER_TASK_MODEL = './resources/Zeebe_User_Task_Process.bpmn';
const USER_TASK_MODEL_ID = 'Zeebe_User_Task_Process';

/**
 * Deploys the user-task model under the given process id — the workhorse of
 * the draining tests, which need a definition that parks on a user task.
 *
 * Redeploying the same id needs a `nameSuffix`: without a content change
 * Zeebe deduplicates the deployment and returns the existing version.
 */
export async function deployUserTaskProcess(
  processDefinitionId: string,
  nameSuffix = '',
) {
  const deployment = await deployWithSubstitutions(USER_TASK_MODEL, {
    [USER_TASK_MODEL_ID]: processDefinitionId,
    ...(nameSuffix
      ? {
          [`name="${processDefinitionId}"`]: `name="${processDefinitionId}${nameSuffix}"`,
        }
      : {}),
  });
  return deployment.processes[0];
}

/** Deploys `count` versions of the user-task model under one process id. */
export async function deployUserTaskProcessVersions(
  processDefinitionId: string,
  count: number,
) {
  const versions = [];
  for (let version = 1; version <= count; version++) {
    versions.push(
      await deployUserTaskProcess(
        processDefinitionId,
        version === 1 ? '' : `-v${version}`,
      ),
    );
  }
  return versions;
}

/** Polls until the search `filter` returns exactly `expectedKeys`, in any order. */
export async function expectProcessDefinitionKeys(
  request: APIRequestContext,
  filter: Record<string, unknown>,
  expectedKeys: string[],
): Promise<void> {
  await expect(async () => {
    const items = await searchProcessDefinitionItems(request, {filter});
    expect(items.map((item) => item.processDefinitionKey).sort()).toEqual(
      [...expectedKeys].sort(),
    );
  }).toPass(defaultAssertionOptions);
}

/**
 * Deploys a single-service-task definition under a unique id and starts one
 * instance of it. Process id and job type are unique per call, so a worker in
 * another test cannot activate this instance's job.
 */
export async function startServiceTaskInstance(prefix: string) {
  const processDefinitionId = uniquePrefixedId(prefix);
  const jobType = uniquePrefixedId(`${prefix}-job`);
  await deployServiceTaskProcess(processDefinitionId, jobType);
  const instance = await createInstanceOnceDeployed(processDefinitionId, 1);
  return {
    processDefinitionId,
    jobType,
    processInstanceKey: instance.processInstanceKey,
  };
}

export async function partitionsCount(
  request: APIRequestContext,
): Promise<number> {
  const res = await request.get(buildUrl('/topology'), {
    headers: jsonHeaders(),
  });
  await assertStatusCode(res, 200);
  return (await res.json()).partitionsCount as number;
}

/**
 * The partition that minted a key, encoded in its high bits. A definition key
 * is minted on the deployment partition, which therefore serves every delete of
 * that definition.
 */
export function partitionOf(key: string): number {
  return Number(BigInt(key) >> 51n);
}

/**
 * Starts instances of `processDefinitionId` until one lands on `partition`,
 * returning all of them. `onCreated` receives every instance key as soon as it
 * exists, so a later failure still leaves the earlier ones for teardown.
 *
 * Placement is round-robin and the gateway's offset is shared with the specs
 * running in parallel, so a fixed instance count cannot guarantee a given
 * partition is covered.
 */
export async function createInstancesUntilOn(
  processDefinitionId: string,
  partition: number,
  maxAttempts: number,
  onCreated?: (processInstanceKey: string) => void,
) {
  const instances = [];
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    const instance = await createInstanceOnceDeployed(processDefinitionId, 1);
    onCreated?.(instance.processInstanceKey);
    instances.push(instance);
    if (partitionOf(instance.processInstanceKey) === partition) {
      break;
    }
  }
  return instances;
}

const SUSPENSION_ENDPOINT = '/process-definitions/suspension';
const RESUMPTION_ENDPOINT = '/process-definitions/resumption';

export type ProcessDefinitionSelector =
  | {processDefinitionKey: string}
  | {
      processDefinitionId: string;
      processDefinitionVersion?: number;
      tenantId?: string;
    };

export type SuspensionRequest = ProcessDefinitionSelector & {
  includeProcessInstances?: boolean;
};

export type SuspensionOutcome =
  | 'SUSPENDED'
  | 'ALREADY_SUSPENDED'
  | 'RESUMED'
  | 'ALREADY_RESUMED'
  | 'DRAINING';

export function suspendProcessDefinitions(
  request: APIRequestContext,
  selector: SuspensionRequest,
  token?: string,
): Promise<APIResponse> {
  return request.post(buildUrl(SUSPENSION_ENDPOINT), {
    headers: jsonHeaders(token),
    data: selector,
  });
}

export function resumeProcessDefinitions(
  request: APIRequestContext,
  selector: SuspensionRequest,
  token?: string,
): Promise<APIResponse> {
  return request.post(buildUrl(RESUMPTION_ENDPOINT), {
    headers: jsonHeaders(token),
    data: selector,
  });
}

async function outcomesAndBatchKey(
  response: APIResponse,
  path: typeof SUSPENSION_ENDPOINT | typeof RESUMPTION_ENDPOINT,
): Promise<{
  outcomes: Array<[number, SuspensionOutcome]>;
  batchOperationKey: string | null;
}> {
  await assertStatusCode(response, 200);
  await validateResponse({path, method: 'POST', status: '200'}, response);
  const body = await response.json();
  const outcomes = (
    body.processDefinitions as Array<{
      processDefinitionVersion: number;
      outcome: SuspensionOutcome;
    }>
  )
    .map((p): [number, SuspensionOutcome] => [
      p.processDefinitionVersion,
      p.outcome,
    ])
    .sort(([a], [b]) => a - b);
  return {outcomes, batchOperationKey: body.batchOperationKey};
}

/**
 * Asserts a 200 suspension or resumption response of a request without
 * `includeProcessInstances`, which creates no batch, and returns its outcomes
 * as `[version, outcome]` pairs sorted by version, so callers can compare them
 * whatever order the versions were resolved in.
 */
export async function suspensionOutcomes(
  response: APIResponse,
  path: typeof SUSPENSION_ENDPOINT | typeof RESUMPTION_ENDPOINT,
): Promise<Array<[number, SuspensionOutcome]>> {
  const {outcomes, batchOperationKey} = await outcomesAndBatchKey(
    response,
    path,
  );
  expect(batchOperationKey).toBeNull();
  return outcomes;
}

export async function suspendAndListOutcomes(
  request: APIRequestContext,
  selector: ProcessDefinitionSelector,
) {
  return suspensionOutcomes(
    await suspendProcessDefinitions(request, selector),
    SUSPENSION_ENDPOINT,
  );
}

export async function resumeAndListOutcomes(
  request: APIRequestContext,
  selector: ProcessDefinitionSelector,
) {
  return suspensionOutcomes(
    await resumeProcessDefinitions(request, selector),
    RESUMPTION_ENDPOINT,
  );
}

/**
 * Suspends with `includeProcessInstances` and returns the outcomes, as
 * `suspensionOutcomes` sorts them, with the key of the batch that suspends the
 * running instances. The flag creates that batch even when no version changes
 * state, so the key is asserted present.
 */
export async function suspendIncludingInstances(
  request: APIRequestContext,
  selector: ProcessDefinitionSelector,
  token?: string,
) {
  const result = await outcomesAndBatchKey(
    await suspendProcessDefinitions(
      request,
      {...selector, includeProcessInstances: true},
      token,
    ),
    SUSPENSION_ENDPOINT,
  );
  expect(result.batchOperationKey).toEqual(expect.any(String));
  return result as {
    outcomes: Array<[number, SuspensionOutcome]>;
    batchOperationKey: string;
  };
}

/** The resume counterpart of `suspendIncludingInstances`. */
export async function resumeIncludingInstances(
  request: APIRequestContext,
  selector: ProcessDefinitionSelector,
  token?: string,
) {
  const result = await outcomesAndBatchKey(
    await resumeProcessDefinitions(
      request,
      {...selector, includeProcessInstances: true},
      token,
    ),
    RESUMPTION_ENDPOINT,
  );
  expect(result.batchOperationKey).toEqual(expect.any(String));
  return result as {
    outcomes: Array<[number, SuspensionOutcome]>;
    batchOperationKey: string;
  };
}

/**
 * Suspends one version and waits until search reports it `SUSPENDED`. Search is
 * fed by the deployment partition only, so this says nothing about the other
 * partitions; tests that assert rejected creations follow it with
 * `waitUntilSuspendedOnEveryPartition`.
 */
export async function suspendDefinitionAndWait(
  request: APIRequestContext,
  processDefinitionKey: string,
): Promise<void> {
  const outcomes = await suspendAndListOutcomes(request, {
    processDefinitionKey,
  });
  expect(outcomes.map(([, outcome]) => outcome)).toEqual(['SUSPENDED']);
  await expectProcessDefinitionState(
    request,
    processDefinitionKey,
    'SUSPENDED',
  );
}

export async function resumeDefinitionAndWait(
  request: APIRequestContext,
  processDefinitionKey: string,
): Promise<void> {
  const outcomes = await resumeAndListOutcomes(request, {
    processDefinitionKey,
  });
  expect(outcomes.map(([, outcome]) => outcome)).toEqual(['RESUMED']);
  await expectProcessDefinitionState(request, processDefinitionKey, 'ACTIVE');
}

export function createProcessInstanceRequest(
  request: APIRequestContext,
  data: Record<string, unknown>,
): Promise<APIResponse> {
  return request.post(buildUrl('/process-instances'), {
    headers: jsonHeaders(),
    data,
  });
}

/**
 * Creates instances of `processDefinitionKey` over REST until every partition
 * holds one or `maxAttempts` is reached, returning the partitions reached. A
 * create rejected 404 is retried while the deployment is still reaching its
 * partition; every other create must answer 200. `onCreated` receives every
 * instance key as soon as it exists, so a later failure still leaves the
 * earlier ones for teardown.
 */
export async function createInstancesUntilEveryPartition(
  request: APIRequestContext,
  processDefinitionKey: string,
  partitions: number,
  maxAttempts: number,
  onCreated: (processInstanceKey: string) => void,
): Promise<Set<number>> {
  const reached = new Set<number>();
  for (
    let attempt = 0;
    attempt < maxAttempts && reached.size < partitions;
    attempt++
  ) {
    const deadline = Date.now() + 30_000;
    let res = await createProcessInstanceRequest(request, {
      processDefinitionKey,
    });
    while (res.status() === 404 && Date.now() < deadline) {
      await sleep(500);
      res = await createProcessInstanceRequest(request, {processDefinitionKey});
    }
    await assertStatusCode(res, 200);
    const {processInstanceKey} = await res.json();
    onCreated(processInstanceKey);
    reached.add(partitionOf(processInstanceKey));
  }
  return reached;
}

export type SuspendedVersion = {
  processDefinitionKey: string;
  processDefinitionId: string;
  processDefinitionVersion: number;
};

/**
 * Creates instances of the suspended version until `partitions * 2` creates in a
 * row are rejected as suspended, and returns the keys of any that were still
 * created on the way, each also handed to `onCreated` for teardown.
 *
 * The suspend response does not wait for the distributed command, so a partition
 * that has not applied it yet still creates instances. A run of rejections spans
 * the gateway's round-robin; the counter is shared with parallel specs, so the
 * draws are not guaranteed to be distinct partitions, hence the doubled run.
 */
export async function waitUntilSuspendedOnEveryPartition(
  request: APIRequestContext,
  suspended: SuspendedVersion,
  partitions: number,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  const created: string[] = [];
  const required = partitions * 2;
  let rejectionsInARow = 0;
  for (
    let attempt = 0;
    attempt < partitions * 20 && rejectionsInARow < required;
    attempt++
  ) {
    const res = await createProcessInstanceRequest(request, {
      processDefinitionKey: suspended.processDefinitionKey,
    });
    if (res.status() === 200) {
      const {processInstanceKey} = await res.json();
      onCreated(processInstanceKey);
      created.push(processInstanceKey);
      rejectionsInARow = 0;
      continue;
    }
    await expectCreationRejectedAsSuspended(
      res,
      suspended.processDefinitionId,
      suspended.processDefinitionVersion,
    );
    rejectionsInARow++;
  }
  expect(rejectionsInARow).toBe(required);
  return created;
}

/**
 * The resume counterpart: creates instances until `partitions * 2` creates in a
 * row succeed, tolerating suspended rejections from partitions that have not
 * applied the resume yet. Returns every created key, each also handed to
 * `onCreated`.
 */
export async function waitUntilActiveOnEveryPartition(
  request: APIRequestContext,
  resumed: SuspendedVersion,
  partitions: number,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  const created: string[] = [];
  const required = partitions * 2;
  let createdInARow = 0;
  for (
    let attempt = 0;
    attempt < partitions * 20 && createdInARow < required;
    attempt++
  ) {
    const res = await createProcessInstanceRequest(request, {
      processDefinitionKey: resumed.processDefinitionKey,
    });
    if (res.status() !== 200) {
      await expectCreationRejectedAsSuspended(
        res,
        resumed.processDefinitionId,
        resumed.processDefinitionVersion,
      );
      createdInARow = 0;
      continue;
    }
    const {processInstanceKey} = await res.json();
    onCreated(processInstanceKey);
    created.push(processInstanceKey);
    createdInARow++;
  }
  expect(createdInARow).toBe(required);
  return created;
}

const NO_NONE_START_EVENT =
  'Expected to create instance of process with none start event, but there is no such event';

/**
 * `waitUntilSuspendedOnEveryPartition` and `waitUntilActiveOnEveryPartition` for
 * a version that only has event start events. A create is refused there either
 * way, but the suspension is checked first, so the refusal tells which state a
 * partition has applied: `partitions * 2` refusals in a row naming `state`
 * mean every partition has applied it. A 404 from a partition the deployment
 * has not reached yet breaks the run and is retried. The streak shares the
 * limits described on `waitUntilSuspendedOnEveryPartition`.
 */
export async function waitUntilEventStartedVersionOnEveryPartition(
  request: APIRequestContext,
  version: SuspendedVersion,
  state: 'SUSPENDED' | 'ACTIVE',
  partitions: number,
): Promise<void> {
  const required = partitions * 2;
  let matchingInARow = 0;
  for (
    let attempt = 0;
    attempt < partitions * 20 && matchingInARow < required;
    attempt++
  ) {
    const res = await createProcessInstanceRequest(request, {
      processDefinitionKey: version.processDefinitionKey,
    });
    if (res.status() === 404) {
      matchingInARow = 0;
      await sleep(500);
      continue;
    }
    await assertStatusCode(res, 409);
    const detail = String((await res.json()).detail);
    const suspended = detail.includes('but it is suspended');
    expect(detail).toContain(
      suspended
        ? `process with ID '${version.processDefinitionId}' and version ${version.processDefinitionVersion}`
        : NO_NONE_START_EVENT,
    );
    matchingInARow =
      suspended === (state === 'SUSPENDED') ? matchingInARow + 1 : 0;
  }
  expect(matchingInARow).toBe(required);
}

export async function suspendEventStartedDefinitionOnEveryPartition(
  request: APIRequestContext,
  version: SuspendedVersion,
): Promise<void> {
  await suspendDefinitionAndWait(request, version.processDefinitionKey);
  await waitUntilEventStartedVersionOnEveryPartition(
    request,
    version,
    'SUSPENDED',
    await partitionsCount(request),
  );
}

export async function resumeEventStartedDefinitionOnEveryPartition(
  request: APIRequestContext,
  version: SuspendedVersion,
): Promise<void> {
  await resumeDefinitionAndWait(request, version.processDefinitionKey);
  await waitUntilEventStartedVersionOnEveryPartition(
    request,
    version,
    'ACTIVE',
    await partitionsCount(request),
  );
}

/**
 * Suspends one version and waits until every partition has applied it, so a
 * following step acts on a version that is suspended everywhere. Returns the
 * keys of instances still created on the way, each also handed to `onCreated`.
 */
export async function suspendDefinitionOnEveryPartition(
  request: APIRequestContext,
  version: SuspendedVersion,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  await suspendDefinitionAndWait(request, version.processDefinitionKey);
  return waitUntilSuspendedOnEveryPartition(
    request,
    version,
    await partitionsCount(request),
    onCreated,
  );
}

/** The resume counterpart of `suspendDefinitionOnEveryPartition`. */
export async function resumeDefinitionOnEveryPartition(
  request: APIRequestContext,
  version: SuspendedVersion,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  await resumeDefinitionAndWait(request, version.processDefinitionKey);
  return waitUntilActiveOnEveryPartition(
    request,
    version,
    await partitionsCount(request),
    onCreated,
  );
}

/**
 * Creates `count` instances over REST, retrying a create rejected 404 while
 * the deployment is still reaching its partition, and waits until search
 * returns them.
 * Batch operations select their items from secondary storage, so a batch
 * started before the export would miss instances that already exist.
 */
export async function createInstancesUntilSearchable(
  request: APIRequestContext,
  processDefinitionKey: string,
  count: number,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  const created: string[] = [];
  for (let i = 0; i < count; i++) {
    const deadline = Date.now() + 30_000;
    let res = await createProcessInstanceRequest(request, {
      processDefinitionKey,
    });
    while (res.status() === 404 && Date.now() < deadline) {
      await sleep(500);
      res = await createProcessInstanceRequest(request, {processDefinitionKey});
    }
    await assertStatusCode(res, 200);
    const {processInstanceKey} = await res.json();
    onCreated(processInstanceKey);
    created.push(processInstanceKey);
  }
  await expectProcessInstanceCount(
    request,
    {processDefinitionKey},
    count,
    extendedAssertionOptions,
  );
  return created;
}

/**
 * Starts `count` instances, waits until search returns them, then suspends the
 * version on every partition. Returns every instance of the version, including
 * any still created while the suspension was spreading, once search returns
 * all of them, so a batch selecting by definition sees the full set.
 */
export async function createInstancesOfSuspendedVersion(
  request: APIRequestContext,
  version: SuspendedVersion,
  count: number,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  const created = await createInstancesUntilSearchable(
    request,
    version.processDefinitionKey,
    count,
    onCreated,
  );
  const slippedThrough = await suspendDefinitionOnEveryPartition(
    request,
    version,
    onCreated,
  );
  const instances = [...created, ...slippedThrough];
  await expectProcessInstanceCount(
    request,
    {processDefinitionKey: version.processDefinitionKey},
    instances.length,
    extendedAssertionOptions,
  );
  return instances;
}

/** Polls GET by key, the endpoint a client reads a single definition with. */
export async function expectProcessDefinitionStateByKey(
  request: APIRequestContext,
  processDefinitionKey: string,
  expectedState: ProcessDefinitionState,
): Promise<void> {
  await expect(async () => {
    const res = await request.get(
      buildUrl('/process-definitions/{processDefinitionKey}', {
        processDefinitionKey,
      }),
      {headers: jsonHeaders()},
    );
    await assertStatusCode(res, 200);
    expect((await res.json()).state).toBe(expectedState);
  }).toPass(defaultAssertionOptions);
}

export async function expectCreationRejectedAsSuspended(
  response: APIResponse,
  processDefinitionId: string,
  processDefinitionVersion: number,
): Promise<void> {
  await assertStatusCode(response, 409);
  const body = await response.json();
  expect(body.title).toBe('INVALID_STATE');
  expect(body.detail).toContain(
    `process with ID '${processDefinitionId}' and version ${processDefinitionVersion}`,
  );
  expect(body.detail).toContain('but it is suspended');
}

/**
 * Starts one instance of `processDefinitionId` away from `partition`,
 * cancelling any that land on it so that partition keeps none of the
 * definition's running instances. Returns undefined if none landed elsewhere.
 */
export async function createInstanceAwayFrom(
  processDefinitionId: string,
  partition: number,
  maxAttempts: number,
) {
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    const instance = await createInstanceOnceDeployed(processDefinitionId, 1);
    if (partitionOf(instance.processInstanceKey) !== partition) {
      return instance;
    }
    await cancelProcessInstance(instance.processInstanceKey);
  }
  return undefined;
}

/**
 * Starts instances of version 1 until one lands on partition 1, waits until
 * search returns them, then deletes the version and waits until it is
 * `DRAINING`. Suspend and resume resolve a version on partition 1, so only an
 * instance there keeps a draining version visible to them (camunda#73259).
 * Returns the instance keys, each also handed to `onCreated` for teardown.
 */
export async function drainWithInstanceOnPartitionOne(
  request: APIRequestContext,
  processDefinitionId: string,
  processDefinitionKey: string,
  onCreated: (processInstanceKey: string) => void,
): Promise<string[]> {
  const instances = await createInstancesUntilOn(
    processDefinitionId,
    1,
    10 * (await partitionsCount(request)),
    onCreated,
  );
  const keys = instances.map((instance) => instance.processInstanceKey);
  expect(keys.map(partitionOf), 'no instance landed on partition 1').toContain(
    1,
  );
  await expectProcessInstanceCount(
    request,
    {processDefinitionKey},
    keys.length,
    extendedAssertionOptions,
  );
  await drainProcessDefinition(request, processDefinitionKey);
  return keys;
}
