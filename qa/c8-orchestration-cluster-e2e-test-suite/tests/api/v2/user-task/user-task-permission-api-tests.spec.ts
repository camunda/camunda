/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {
  assertForbiddenRequest,
  buildUrl,
  jsonHeaders,
} from '../../../../utils/http';
import {defaultAssertionOptions} from '../../../../utils/constants';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {
<<<<<<< HEAD
  createUser,
  findUserTask,
  grantUserResourceAuthorization,
=======
  cleanupAuthorizations,
  createGroup,
  createUserWithHeaders,
  findUserTask,
  createUserWithResourceGrant,
  type UserWithToken,
  grantUserTaskAuthorization,
  lookupUserTask,
>>>>>>> 5026e892578 (test: create users with a resource grant through one shared e2e helper)
  setupProcessInstanceForTests,
} from '@requestHelpers';

const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform any of the operations: 'READ_USER_TASK' on 'PROCESS_DEFINITION' or 'READ' on 'USER_TASK'";
const UPDATE_USER_TASK_FORBIDDEN_DETAIL =
  "Insufficient permissions to perform operation 'UPDATE_USER_TASK' on resource 'PROCESS_DEFINITION'";

test.describe.serial('User Task Permission API - Forbidden', () => {
  const {state, beforeAll, beforeEach, afterEach} =
    setupProcessInstanceForTests('user_task_api_test_process');

  let userWithoutPermissions: UserWithToken;

  test.beforeAll(async ({request}) => {
    await beforeAll();

    userWithoutPermissions = await createUserWithResourceGrant(request);
  });

  test.beforeEach(beforeEach);

  test.afterEach(afterEach);

  test.afterAll(async ({request}) => {
    if (userWithoutPermissions)
      await cleanupUsers(request, [userWithoutPermissions.username]);
  });

  test('Get user task - forbidden without READ permission', async ({
    request,
  }) => {
    const userTaskKey = await findUserTask(
      request,
      state['processInstanceKey'] as string,
      'CREATED',
    );

    await expect(async () => {
      const res = await request.get(
        buildUrl('/user-tasks/{userTaskKey}', {userTaskKey}),
        {
          headers: jsonHeaders(userWithoutPermissions.token),
        },
      );
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Assign user task - forbidden without UPDATE_USER_TASK permission', async ({
    request,
  }) => {
    const userTaskKey = await findUserTask(
      request,
      state['processInstanceKey'] as string,
      'CREATED',
    );

    await expect(async () => {
      const res = await request.post(
        buildUrl('/user-tasks/{userTaskKey}/assignment', {userTaskKey}),
        {
          headers: jsonHeaders(userWithoutPermissions.token),
          data: {assignee: userWithoutPermissions.username},
        },
      );
      await assertForbiddenRequest(res, UPDATE_USER_TASK_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Unassign user task - forbidden without UPDATE_USER_TASK permission', async ({
    request,
  }) => {
    const userTaskKey = await findUserTask(
      request,
      state['processInstanceKey'] as string,
      'CREATED',
    );

    await expect(async () => {
      const res = await request.delete(
        buildUrl('/user-tasks/{userTaskKey}/assignee', {userTaskKey}),
        {
          headers: jsonHeaders(userWithoutPermissions.token),
        },
      );
      await assertForbiddenRequest(res, UPDATE_USER_TASK_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Update user task - forbidden without UPDATE_USER_TASK permission', async ({
    request,
  }) => {
    const userTaskKey = await findUserTask(
      request,
      state['processInstanceKey'] as string,
      'CREATED',
    );

    await expect(async () => {
      const res = await request.patch(
        buildUrl('/user-tasks/{userTaskKey}', {userTaskKey}),
        {
          headers: jsonHeaders(userWithoutPermissions.token),
          data: {
            changeset: {priority: 80},
            action: 'customUpdate',
          },
        },
      );
      await assertForbiddenRequest(res, UPDATE_USER_TASK_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Complete user task - forbidden without UPDATE_USER_TASK permission', async ({
    request,
  }) => {
    const userTaskKey = await findUserTask(
      request,
      state['processInstanceKey'] as string,
      'CREATED',
    );

    await expect(async () => {
      const res = await request.post(
        buildUrl('/user-tasks/{userTaskKey}/completion', {userTaskKey}),
        {
          headers: jsonHeaders(userWithoutPermissions.token),
          data: {},
        },
      );
      await assertForbiddenRequest(res, UPDATE_USER_TASK_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });
});
