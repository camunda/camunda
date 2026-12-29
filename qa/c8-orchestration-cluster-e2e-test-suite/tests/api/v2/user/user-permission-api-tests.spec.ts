/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {APIRequestContext, expect, test} from '@playwright/test';
import {
  assertForbiddenRequest,
  assertStatusCode,
  buildUrl,
  jsonHeaders,
} from '../../../../utils/http';
import {
  CREATE_NEW_USER,
  UPDATE_USER,
} from '../../../../utils/beans/requestBeans';
import {
  defaultAssertionOptions,
  extendedAssertionOptions,
} from '../../../../utils/constants';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {
  createUser,
  createUserWithResourceGrant,
  type UserWithToken,
} from '@requestHelpers';
import {validateResponse} from 'json-body-assertions';

const USERS_ENDPOINT = '/users';
const USER_ENDPOINT = '/users/{username}';
const SEARCH_ENDPOINT = '/users/search';

const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform operation 'READ' on resource 'USER'";
const commandForbiddenDetail = (permission: 'CREATE' | 'UPDATE' | 'DELETE') =>
  `Insufficient permissions to perform operation '${permission}' on resource 'USER'`;

const searchUsernames = async (
  request: APIRequestContext,
  usernames: string[],
  token?: string,
): Promise<string[]> => {
  const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
    headers: jsonHeaders(token),
    data: {filter: {username: {$in: usernames}}},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
    res,
  );
  const body = await res.json();
  expect(body.page.totalItems).toBe(body.items.length);
  return body.items.map((item: {username: string}) => item.username).sort();
};

test.describe('User Permission API', () => {
  const forbiddenUser = CREATE_NEW_USER();

  let targetUser: Awaited<ReturnType<typeof createUser>>;
  let userWithoutPermissions: UserWithToken;

  const expectTargetUserUnchanged = async (request: APIRequestContext) => {
    const res = await request.get(
      buildUrl(USER_ENDPOINT, {username: targetUser.username}),
      {headers: jsonHeaders()},
    );
    await assertStatusCode(res, 200);
    await validateResponse(
      {path: USER_ENDPOINT, method: 'GET', status: '200'},
      res,
    );
    expect(await res.json()).toMatchObject({
      username: targetUser.username,
      name: targetUser.name,
      email: targetUser.email,
    });
  };

  test.beforeAll(async ({request}) => {
    targetUser = await createUser(request);
    userWithoutPermissions = await createUserWithResourceGrant(request);

    const usernames = [targetUser.username, userWithoutPermissions.username];
    await expect(async () => {
      expect(await searchUsernames(request, usernames)).toEqual(
        [...usernames].sort(),
      );
    }).toPass(extendedAssertionOptions);
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(
      request,
      [targetUser, userWithoutPermissions, forbiddenUser]
        .filter(Boolean)
        .map((user) => user.username),
    );
  });

  test('Create user - forbidden without CREATE permission', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const res = await request.post(buildUrl(USERS_ENDPOINT), {
        headers: jsonHeaders(userWithoutPermissions.token),
        data: forbiddenUser,
      });

      // then
      // Requires CREATE on USER.
      await assertForbiddenRequest(res, commandForbiddenDetail('CREATE'));
    }).toPass(defaultAssertionOptions);
  });

  test('Update user - forbidden without UPDATE permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(USER_ENDPOINT, {username: targetUser.username});

    await expect(async () => {
      // when
      const res = await request.put(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
        data: UPDATE_USER(),
      });

      // then
      // Requires UPDATE on USER for the username.
      await assertForbiddenRequest(res, commandForbiddenDetail('UPDATE'));
      await expectTargetUserUnchanged(request);
    }).toPass(defaultAssertionOptions);
  });

  test('Delete user - forbidden without DELETE permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(USER_ENDPOINT, {username: targetUser.username});

    await expect(async () => {
      // when
      const res = await request.delete(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
      });

      // then
      // Requires DELETE on USER for the username.
      await assertForbiddenRequest(res, commandForbiddenDetail('DELETE'));
      await expectTargetUserUnchanged(request);
    }).toPass(defaultAssertionOptions);
  });

  test('Get user - forbidden without READ permission', async ({request}) => {
    // given
    const url = buildUrl(USER_ENDPOINT, {username: targetUser.username});

    await expect(async () => {
      // when
      const res = await request.get(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
      });

      // then
      // Requires READ on USER for the username.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Search users - other users filtered out without READ permission', async ({
    request,
  }) => {
    // given
    const {username, token} = userWithoutPermissions;

    await expect(async () => {
      // when
      const usernames = await searchUsernames(
        request,
        [targetUser.username, username],
        token,
      );

      // then
      // Search requires READ on USER, which every user is granted on itself at
      // creation; other users are filtered from the result instead of rejected.
      expect(usernames).toEqual([username]);
    }).toPass(defaultAssertionOptions);
  });
});
