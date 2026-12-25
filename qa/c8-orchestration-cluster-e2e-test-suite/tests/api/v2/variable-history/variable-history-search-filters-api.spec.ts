/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test, type APIRequestContext} from '@playwright/test';
import {
  cancelProcessInstance,
  deployWithSubstitutions,
} from '../../../../utils/zeebeClient';
import {assertStatusCode, buildUrl, jsonHeaders} from '../../../../utils/http';
import {
  defaultAssertionOptions,
  generateUniqueId,
  uniquePrefixedId,
} from '../../../../utils/constants';
import {validateResponse} from '../../../../json-body-assertions';
import {completeUserTask, searchUserTasks} from '@requestHelpers';

const SEARCH_ENDPOINT = '/variables/history/search';
const RESOURCE_PATH = './resources/variable_history_filters_process.bpmn';
const TASK_ID_PLACEHOLDER = 'variable_history_filters_task';

type VariableHistoryItem = {
  variableKey: string;
  name: string;
  value: string;
  scopeKey: string;
  elementId: string | null;
  elementInstanceKey: string | null;
  processInstanceKey: string;
  variableOperationType: string;
};

async function searchHistory(
  request: APIRequestContext,
  filter: Record<string, string>,
): Promise<VariableHistoryItem[]> {
  const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
    headers: jsonHeaders(),
    data: {filter},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
    res,
  );
  return (await res.json()).items as VariableHistoryItem[];
}

async function createInstance(
  request: APIRequestContext,
  processDefinitionKey: string,
  variables: Record<string, unknown>,
): Promise<string> {
  const res = await request.post(buildUrl('/process-instances'), {
    headers: jsonHeaders(),
    data: {processDefinitionKey, variables},
  });
  await assertStatusCode(res, 200);
  return (await res.json()).processInstanceKey as string;
}

async function putVariables(
  request: APIRequestContext,
  elementInstanceKey: string,
  variables: Record<string, unknown>,
  local = false,
): Promise<void> {
  const res = await request.put(
    buildUrl('/element-instances/{elementInstanceKey}/variables', {
      elementInstanceKey,
    }),
    {headers: jsonHeaders(), data: {variables, local}},
  );
  await assertStatusCode(res, 204);
}

test.describe('Variable History API - search filters', () => {
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip(
    process.env.DATABASE === 'RDBMS',
    'Reading the variable history from RDBMS is not implemented yet: camunda/pdp-3517-variable-trace#158',
  );

  const x = `x_${generateUniqueId()}`;
  const y = `y_${generateUniqueId()}`;
  const taskId = uniquePrefixedId(TASK_ID_PLACEHOLDER);
  let firstInstanceKey: string;
  let secondInstanceKey: string;
  let taskElementInstanceKey: string;
  let globalXVariableKey: string;

  test.beforeAll(async ({request}) => {
    const deployment = await deployWithSubstitutions(RESOURCE_PATH, {
      [TASK_ID_PLACEHOLDER]: taskId,
    });
    const processDefinitionKey = deployment.processes[0].processDefinitionKey;

    firstInstanceKey = await createInstance(request, processDefinitionKey, {
      [x]: 'global',
    });
    secondInstanceKey = await createInstance(request, processDefinitionKey, {
      [x]: 'second',
    });
    await putVariables(request, firstInstanceKey, {[x]: 'updated'});

    let userTaskKey = '';
    await expect(async () => {
      const res = await searchUserTasks(request, {
        filter: {processInstanceKey: firstInstanceKey, elementId: taskId},
      });
      await assertStatusCode(res, 200);
      const items = (await res.json()).items;
      expect(items).toHaveLength(1);
      userTaskKey = items[0].userTaskKey;
      taskElementInstanceKey = items[0].elementInstanceKey;
    }).toPass(defaultAssertionOptions);

    await putVariables(request, taskElementInstanceKey, {[x]: 'local'}, true);
    const completion = await completeUserTask(request, userTaskKey, {
      variables: {[y]: 'approved'},
    });
    await assertStatusCode(completion, 204);

    await expect(async () => {
      const firstItems = await searchHistory(request, {
        processInstanceKey: firstInstanceKey,
      });
      expect(firstItems).toHaveLength(4);
      globalXVariableKey = firstItems.find(
        (item) => item.name === x && item.scopeKey === firstInstanceKey,
      )!.variableKey;
      expect(
        await searchHistory(request, {processInstanceKey: secondInstanceKey}),
      ).toHaveLength(1);
    }).toPass(defaultAssertionOptions);
  });

  test.afterAll(async () => {
    await cancelProcessInstance(firstInstanceKey);
    await cancelProcessInstance(secondInstanceKey);
  });

  test('Filter by variableKey returns the changes of that variable', async ({
    request,
  }) => {
    const items = await searchHistory(request, {
      variableKey: globalXVariableKey,
    });

    expect(items.map((item) => item.value)).toEqual(['"global"', '"updated"']);
    for (const item of items) {
      expect(item).toMatchObject({
        variableKey: globalXVariableKey,
        processInstanceKey: firstInstanceKey,
      });
    }
  });

  test('Filter by name returns the changes of every variable with that name', async ({
    request,
  }) => {
    const items = await searchHistory(request, {name: x});

    expect(items).toHaveLength(4);
    expect(items.every((item) => item.name === x)).toBe(true);
    expect(
      items
        .filter((item) => item.processInstanceKey === firstInstanceKey)
        .map((item) => item.value)
        .sort(),
    ).toEqual(['"global"', '"local"', '"updated"']);
    expect(
      items
        .filter((item) => item.processInstanceKey === secondInstanceKey)
        .map((item) => item.value),
    ).toEqual(['"second"']);
  });

  test('Filter by scopeKey returns the changes of the local variable', async ({
    request,
  }) => {
    const items = await searchHistory(request, {
      scopeKey: taskElementInstanceKey,
    });

    expect(items).toHaveLength(1);
    expect(items[0]).toMatchObject({
      name: x,
      value: '"local"',
      scopeKey: taskElementInstanceKey,
      processInstanceKey: firstInstanceKey,
    });
  });

  test('Filter by elementId returns the change made by the user task', async ({
    request,
  }) => {
    const items = await searchHistory(request, {elementId: taskId});

    expect(items).toHaveLength(1);
    expect(items[0]).toMatchObject({
      name: y,
      value: '"approved"',
      elementId: taskId,
      variableOperationType: 'USER_TASK_COMPLETION',
      processInstanceKey: firstInstanceKey,
    });
  });

  test('Filter by elementInstanceKey returns the change made by the user task', async ({
    request,
  }) => {
    const items = await searchHistory(request, {
      elementInstanceKey: taskElementInstanceKey,
    });

    expect(items).toHaveLength(1);
    expect(items[0]).toMatchObject({
      name: y,
      value: '"approved"',
      elementInstanceKey: taskElementInstanceKey,
      variableOperationType: 'USER_TASK_COMPLETION',
      processInstanceKey: firstInstanceKey,
    });
  });

  test('Filter by processInstanceKey returns only the changes of that instance', async ({
    request,
  }) => {
    const items = await searchHistory(request, {
      processInstanceKey: firstInstanceKey,
    });

    expect(items).toHaveLength(4);
    expect(
      items.every((item) => item.processInstanceKey === firstInstanceKey),
    ).toBe(true);
    expect(items.map((item) => item.name).sort()).toEqual([x, x, x, y].sort());
  });
});
