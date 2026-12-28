/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {
  assertBadRequest,
  assertStatusCode,
  assertUnauthorizedRequest,
  buildUrl,
  jsonHeaders,
} from '../../../../utils/http';
import {
  defaultAssertionOptions,
  extendedAssertionOptions,
} from '../../../../utils/constants';
import {cancelProcessInstance} from '../../../../utils/zeebeClient';
import {
  assignUserTaskAndExpectAssigned,
  completeUserTask,
  expectUserTasks,
  searchUserTaskPages,
  searchUserTasksAndExpectOk,
  setupProcessInstanceForTests,
  setVariablesViaApi,
  startDisplayNameTasks,
  updateUserTask,
  variableValues,
} from '@requestHelpers';
import {validateResponseShape} from '../../../../json-body-assertions';

/* eslint-disable playwright/expect-expect */
test.describe.parallel('Search User Task Tests', () => {
  const {state, beforeAll, beforeEach, afterEach} =
    setupProcessInstanceForTests('process_with_multiple_user_tasks');

  test.beforeAll(beforeAll);

  test.beforeEach(beforeEach);

  test.afterEach(afterEach);

  test('Search user tasks - success', async ({request}) => {
    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {},
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBeGreaterThan(3);
    }).toPass(defaultAssertionOptions);
  });

  test('Search user tasks - unauthorized', async ({request}) => {
    const res = await request.post(buildUrl('/user-tasks/search'), {
      // No auth headers
      headers: {
        'Content-Type': 'application/json',
      },
    });
    await assertUnauthorizedRequest(res);
  });

  test('Search user tasks - bad request - invalid payload', async ({
    request,
  }) => {
    const res = await request.post(buildUrl('/user-tasks/search'), {
      headers: jsonHeaders(),
      data: {
        // Invalid field
        page: 'invalidValue',
      },
    });
    await assertBadRequest(
      res,
      'At least one of [from, after, before, limit] is required.',
    );
  });

  test('Search user task - filter by processInstanceKey', async ({request}) => {
    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: state['processInstanceKey'],
          },
        },
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBe(3);
    }).toPass(defaultAssertionOptions);
  });

  test('Search user task - filter by processInstanceKey and name', async ({
    request,
  }) => {
    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: state['processInstanceKey'],
            name: 'First user task',
          },
        },
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBe(1);
      expect(json.items[0].name).toBe('First user task');
    }).toPass(defaultAssertionOptions);
  });

  test('Search user task - find no tasks', async ({request}) => {
    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: '9999999999999',
          },
        },
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBe(0);
      expect(json.items).toHaveLength(0);
    }).toPass(defaultAssertionOptions);
  });

  test('Search user task - filter by processDefinitionKey with $in operator', async ({
    request,
  }) => {
    let processDefinitionKey = '';

    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: state['processInstanceKey'],
          },
        },
      });
      const json = await res.json();
      expect(json.items.length).toBeGreaterThan(0);
      processDefinitionKey = String(json.items[0].processDefinitionKey);
    }).toPass(defaultAssertionOptions);

    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processDefinitionKey: {
              $in: [processDefinitionKey, '9999999999999'],
            },
          },
        },
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBeGreaterThanOrEqual(3);
      expect(
        json.items.every(
          (item: {processDefinitionKey: number | string}) =>
            String(item.processDefinitionKey) === processDefinitionKey,
        ),
      ).toBe(true);
    }).toPass(defaultAssertionOptions);
  });

  test('Search user task - filter by processDefinitionId with $like operator', async ({
    request,
  }) => {
    let idSuffix = '';

    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: state['processInstanceKey'],
          },
        },
      });
      const json = await res.json();
      expect(json.items.length).toBeGreaterThan(0);
      // Use a suffix of the ID so the pattern genuinely exercises the * wildcard
      idSuffix = json.items[0].processDefinitionId.slice(-10);
    }).toPass(defaultAssertionOptions);

    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processDefinitionId: {
              $like: `*${idSuffix}`,
            },
          },
        },
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBeGreaterThanOrEqual(3);
      expect(
        json.items.every((item: {processDefinitionId: string}) =>
          item.processDefinitionId.endsWith(idSuffix),
        ),
      ).toBe(true);
    }).toPass(defaultAssertionOptions);
  });

  test('Search user task - filter by processInstanceKey with $exists operator', async ({
    request,
  }) => {
    await expect(async () => {
      const res = await request.post(buildUrl('/user-tasks/search'), {
        headers: jsonHeaders(),
        data: {
          filter: {
            processInstanceKey: {
              $exists: true,
            },
          },
        },
      });
      const json = await res.json();
      validateResponseShape(
        {
          path: '/user-tasks/search',
          method: 'POST',
          status: '200',
        },
        json,
      );
      expect(json.page.totalItems).toBeGreaterThan(0);
      expect(
        json.items.every(
          (item: {processInstanceKey: number | null | undefined}) =>
            item.processInstanceKey !== null &&
            item.processInstanceKey !== undefined,
        ),
      ).toBe(true);
    }).toPass(defaultAssertionOptions);
  });
});

test.describe
  .parallel('Search User Task - display name and selected variables', () => {
  const instancesToCancel: string[] = [];

  test.afterAll(async () => {
    await Promise.all(
      instancesToCancel.map((key) => cancelProcessInstance(key)),
    );
  });

  test('Display name stays and selected variables follow the task until it is completed', async ({
    request,
  }) => {
    const displayName = 'Review order 1001';
    const includeVariables = ['orderNumber', 'status'];
    const {processInstanceKeys, userTaskKeys} = await startDisplayNameTasks(
      request,
      instancesToCancel,
      [{orderNumber: '1001', status: 'new'}],
    );
    const [processInstanceKey] = processInstanceKeys;
    const [userTaskKey] = userTaskKeys;
    let elementInstanceKey = '';

    await test.step('New task has the evaluated name and the process variables', async () => {
      await expect(async () => {
        const {items} = await searchUserTasksAndExpectOk(request, {
          filter: {userTaskKey},
          includeVariables,
        });
        expect(items).toHaveLength(1);
        expect(items[0].displayName).toBe(displayName);
        expect(variableValues(items[0])).toEqual({
          orderNumber: '1001',
          status: 'new',
        });
        elementInstanceKey = items[0].elementInstanceKey;
      }).toPass(extendedAssertionOptions);
    });

    await test.step('Assignment, update and changed variables keep the name', async () => {
      await assignUserTaskAndExpectAssigned(request, userTaskKey, 'demo');
      await updateUserTask(request, userTaskKey, {priority: 77});
      await setVariablesViaApi(request, processInstanceKey, {
        orderNumber: '2002',
        status: 'in progress',
      });

      await expect(async () => {
        const {items} = await searchUserTasksAndExpectOk(request, {
          filter: {userTaskKey},
          includeVariables,
        });
        expect(items).toHaveLength(1);
        expect(items[0]).toMatchObject({
          displayName,
          assignee: 'demo',
          priority: 77,
        });
        expect(variableValues(items[0])).toEqual({
          orderNumber: '2002',
          status: 'in progress',
        });
      }).toPass(extendedAssertionOptions);
    });

    await test.step('A local variable replaces the process variable', async () => {
      await setVariablesViaApi(
        request,
        elementInstanceKey,
        {status: 'local'},
        true,
      );

      await expect(async () => {
        const {items} = await searchUserTasksAndExpectOk(request, {
          filter: {userTaskKey},
          includeVariables,
        });
        expect(items).toHaveLength(1);
        expect(variableValues(items[0])).toEqual({
          orderNumber: '2002',
          status: 'local',
        });
      }).toPass(extendedAssertionOptions);
    });

    await test.step('The completed task is found by its name', async () => {
      await assertStatusCode(await completeUserTask(request, userTaskKey), 204);

      await expect(async () => {
        const {items} = await searchUserTasksAndExpectOk(request, {
          filter: {processInstanceKey, displayName, state: 'COMPLETED'},
          includeVariables,
        });
        expect(items).toHaveLength(1);
        expect(items[0].userTaskKey).toBe(userTaskKey);
        expect(variableValues(items[0])).toEqual({
          orderNumber: '2002',
          status: 'local',
        });
      }).toPass(extendedAssertionOptions);
    });
  });

  test('Sorting by display name across pages returns each task once with its own variables', async ({
    request,
  }) => {
    const variables = ['1003', '1001', '1005', '1002', '1004'].map(
      (orderNumber) => ({orderNumber, customer: `qa-customer-${orderNumber}`}),
    );
    const {processDefinitionId, userTaskKeys} = await startDisplayNameTasks(
      request,
      instancesToCancel,
      variables,
    );
    const ascending = variables
      .map(({orderNumber, customer}, index) => ({
        userTaskKey: userTaskKeys[index],
        displayName: `Review order ${orderNumber}`,
        variables: {orderNumber, customer},
      }))
      .sort((a, b) => a.displayName.localeCompare(b.displayName));

    for (const [order, expected] of [
      ['ASC', ascending],
      ['DESC', [...ascending].reverse()],
    ] as const) {
      await test.step(`Sort ${order}`, async () => {
        await expect(async () => {
          const pages = await searchUserTaskPages(
            request,
            {
              filter: {processDefinitionId},
              sort: [{field: 'displayName', order}],
              includeVariables: ['orderNumber', 'customer'],
            },
            2,
          );
          expect(pages.map((page) => page.length)).toEqual([2, 2, 1]);
          expect(
            pages.flat().map((task) => ({
              userTaskKey: task.userTaskKey,
              displayName: task.displayName,
              variables: variableValues(task),
            })),
          ).toEqual(expected);
        }).toPass(extendedAssertionOptions);
      });
    }
  });

  test('Filter by display name combined with assignee and inside $or', async ({
    request,
  }) => {
    const {processDefinitionId, userTaskKeys} = await startDisplayNameTasks(
      request,
      instancesToCancel,
      [{orderNumber: '1001'}, {orderNumber: '1002'}, {orderNumber: '1003'}],
    );
    const [assignedTask, namedTask] = userTaskKeys;
    await assignUserTaskAndExpectAssigned(request, assignedTask, 'demo');

    await test.step('All conditions have to match', async () => {
      await expectUserTasks(
        request,
        {
          processDefinitionId,
          displayName: {$like: 'Review order *'},
          assignee: 'demo',
        },
        [assignedTask],
      );
      await expectUserTasks(
        request,
        {
          processDefinitionId,
          displayName: 'Review order 1002',
          assignee: 'demo',
        },
        [],
      );
    });

    await test.step('One $or condition is enough', async () => {
      await expectUserTasks(
        request,
        {
          processDefinitionId,
          $or: [{displayName: 'Review order 1002'}, {assignee: 'demo'}],
        },
        [assignedTask, namedTask],
      );
    });
  });
});
