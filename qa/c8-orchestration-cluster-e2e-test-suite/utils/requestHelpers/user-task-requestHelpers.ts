/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {APIRequestContext} from 'playwright-core';
import type {JSONDoc} from '@camunda8/sdk/dist/zeebe/types';
import {expect} from '@playwright/test';
import {
  assertRequiredFields,
  assertStatusCode,
  buildUrl,
  jsonHeaders,
  paginatedResponseFields,
} from '../http';
import {userTaskSearchPageResponseRequiredFields} from '../beans/requestBeans';
import {
  defaultAssertionOptions,
  extendedAssertionOptions,
  uniquePrefixedId,
} from '../constants';
import {validateResponse} from 'json-body-assertions';
import {
  createInstanceOnceDeployed,
  deployUserTaskProcess,
} from './process-definition-requestHelpers';
import {
  deployWithSubstitutions,
  waitForLatestProcessVersion,
} from '../zeebeClient';

export async function findUserTask(
  request: APIRequestContext,
  procKey: string,
  state: string,
  elementId?: string,
  assertionOptions = defaultAssertionOptions,
) {
  const localState: Record<string, unknown> = {};
  await expect(async () => {
    // Include elementId in the filter when provided so the API only returns
    // results once the indexer has reflected the correct element — avoids
    // intermediate states where the task is found but still carries the old
    // elementId, which would burn retry budget and require a larger timeout.
    const filter: Record<string, string> = {processInstanceKey: procKey};
    if (elementId) {
      filter.elementId = elementId;
    }
    const searchRes = await request.post(buildUrl('/user-tasks/search'), {
      headers: jsonHeaders(),
      data: {filter},
    });
    await assertStatusCode(searchRes, 200);
    await validateResponse(
      {
        path: '/user-tasks/search',
        method: 'POST',
        status: '200',
      },
      searchRes,
    );
    const searchJson = await searchRes.json();

    assertRequiredFields(searchJson, paginatedResponseFields);
    assertRequiredFields(
      searchJson.page,
      userTaskSearchPageResponseRequiredFields,
    );
    expect(searchJson.page.totalItems).toBe(1);
    expect(searchJson.items.length).toBe(1);
    expect(searchJson.items[0].state).toBe(state);
    if (elementId) {
      expect(searchJson.items[0].elementId).toBe(elementId);
    }
    localState['userTaskKey'] = searchJson.items[0].userTaskKey;
  }).toPass(assertionOptions);
  return localState['userTaskKey'] as string;
}
export async function completeUserTask(
  request: APIRequestContext,
  userTaskKey: string,
  payload: unknown = {},
) {
  return await request.post(
    buildUrl('/user-tasks/{userTaskKey}/completion', {userTaskKey}),
    {
      headers: jsonHeaders(),
      data: payload,
      timeout: 60_000,
    },
  );
}

export async function assignUserTaskAndExpectAssigned(
  request: APIRequestContext,
  userTaskKey: string,
  assignee: string,
) {
  const assignment = await request.post(
    buildUrl('/user-tasks/{userTaskKey}/assignment', {userTaskKey}),
    {headers: jsonHeaders(), data: {assignee}},
  );
  await assertStatusCode(assignment, 204);
  await expect(async () => {
    const res = await request.get(
      buildUrl('/user-tasks/{userTaskKey}', {userTaskKey}),
      {headers: jsonHeaders()},
    );
    await assertStatusCode(res, 200);
    expect((await res.json()).assignee ?? null).toBe(assignee);
  }).toPass(extendedAssertionOptions);
}

export async function startUserTaskInstances(
  request: APIRequestContext,
  prefix: string,
  instancesToCancel: string[],
  count = 1,
) {
  const processDefinitionId = uniquePrefixedId(prefix);
  await deployUserTaskProcess(processDefinitionId);
  // Tasklist loads the process options of a custom filter only once, so a
  // definition that is indexed after its tasks would never be listed.
  await waitForLatestProcessVersion(processDefinitionId, 1);
  const processInstanceKeys: string[] = [];
  for (let i = 0; i < count; i++) {
    const {processInstanceKey} = await createInstanceOnceDeployed(
      processDefinitionId,
      1,
    );
    instancesToCancel.push(processInstanceKey);
    processInstanceKeys.push(processInstanceKey);
  }
  const userTaskKeys = await Promise.all(
    processInstanceKeys.map((processInstanceKey) =>
      findUserTask(
        request,
        processInstanceKey,
        'CREATED',
        undefined,
        extendedAssertionOptions,
      ),
    ),
  );
  return {processDefinitionId, processInstanceKeys, userTaskKeys};
}

/**
 * Starts a user task whose linked form holds one of each component. The process
 * is named after its unique id, so the task card can be found by that id.
 */
export async function startBigFormTask(
  request: APIRequestContext,
  instancesToCancel: string[],
  variables: JSONDoc,
) {
  const formId = uniquePrefixedId('all_components_form');
  await deployWithSubstitutions('./resources/all_components_form.form', {
    all_components_form: formId,
  });
  const processDefinitionId = uniquePrefixedId('big_form_process');
  await deployWithSubstitutions('./resources/big_form_process.bpmn', {
    big_form_process: processDefinitionId,
    all_components_form: formId,
  });
  const {processInstanceKey} = await createInstanceOnceDeployed(
    processDefinitionId,
    1,
    variables,
  );
  instancesToCancel.push(processInstanceKey);
  const userTaskKey = await findUserTask(
    request,
    processInstanceKey,
    'CREATED',
    undefined,
    extendedAssertionOptions,
  );
  return {processDefinitionId, processInstanceKey, userTaskKey};
}
