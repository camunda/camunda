/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {APIRequestContext} from 'playwright-core';
import {Serializable} from 'playwright-core/types/structs';
import {
  assertEqualsForKeys,
  assertRequiredFields,
  assertStatusCode,
  buildUrl,
  jsonHeaders,
  encode,
} from '../http';
import {expect} from '@playwright/test';
import {
  authorizationRequiredFieldsWithoutPermissionTypes,
  authorizedComponentRequiredFields,
} from '../beans/requestBeans';
import {validateResponse} from 'json-body-assertions';
import {createUser} from './user-requestHelpers';
import {defaultAssertionOptions} from 'utils/constants';

export interface Authorization {
  ownerId: string;
  ownerType: string;
  resourceId: string;
  resourceType: string;
  permissionTypes: string[];
  authorizationKey?: string;
}

export async function createComponentAuthorization(
  request: APIRequestContext,
  body: Serializable,
) {
  const res = await request.post(buildUrl('/authorizations'), {
    headers: jsonHeaders(),
    data: body,
  });

  await assertStatusCode(res, 201);
  await validateResponse(
    {
      path: '/authorizations',
      method: 'POST',
      status: '201',
    },
    res,
  );
  const json = await res.json();
  assertRequiredFields(json, authorizedComponentRequiredFields);
  return json.authorizationKey;
}

export async function grantUserResourceAuthorization(
  request: APIRequestContext,
  user: {username: string; password: string; name: string; email: string},
) {
  const USER_RESOURCE_AUTHORIZATION = {
    ownerId: user.username,
    ownerType: 'USER',
    resourceId: '*',
    resourceType: 'RESOURCE',
    permissionTypes: ['READ'],
  };

  const authRes = await request.post(buildUrl('/authorizations'), {
    headers: jsonHeaders(),
    data: USER_RESOURCE_AUTHORIZATION,
  });
  expect(authRes.status()).toBe(201);
  await validateResponse(
    {
      path: '/authorizations',
      method: 'POST',
      status: '201',
    },
    authRes,
  );
  const authBody = await authRes.json();

  await expect(async () => {
    const statusRes = await request.get(
      buildUrl('/authorizations/{authorizationKey}', {
        authorizationKey: authBody.authorizationKey,
      }),
      {
        headers: jsonHeaders(),
      },
    );
    await assertStatusCode(statusRes, 200);
    await validateResponse(
      {
        path: '/authorizations/{authorizationKey}',
        method: 'GET',
        status: '200',
      },
      statusRes,
    );
  }).toPass(defaultAssertionOptions);
  return {
    authorizationKey: authBody.authorizationKey,
  };
}

export async function cleanupAuthorizations(
  request: APIRequestContext,
  authorizationKeys: string[],
): Promise<void> {
  if (authorizationKeys.length === 0) return;

  console.log(
    `Cleaning up ${authorizationKeys.length} authorizations via API...`,
  );

  await Promise.allSettled(
    authorizationKeys.map(async (authorizationKey) => {
      try {
        const response = await request.delete(
          buildUrl('/authorizations/{authorizationKey}', {
            authorizationKey: authorizationKey,
          }),
          {headers: jsonHeaders()},
        );
        if (response.status() === 204) {
          console.log(
            `Successfully deleted an authorization: ${authorizationKey}`,
          );
        } else if (response.status() === 404) {
          console.log(
            `Authorization already deleted or doesn't exist: ${authorizationKey}`,
          );
        } else {
          console.warn(
            `Unexpected response status ${response.status()} for authorization ${authorizationKey}`,
          );
        }
      } catch {}
    }),
  );
}

export async function expectAuthorizationCanBeFound(
  request: APIRequestContext,
  authorizationKey: string,
) {
  await expect(async () => {
    const statusRes = await request.get(
      buildUrl('/authorizations/{authorizationKey}', {authorizationKey}),
      {
        headers: jsonHeaders(),
      },
    );
    await assertStatusCode(statusRes, 200);
    await validateResponse(
      {
        path: '/authorizations/{authorizationKey}',
        method: 'GET',
        status: '200',
      },
      statusRes,
    );
  }).toPass({
    intervals: [5_000, 10_000, 15_000, 25_000, 35_000],
    timeout: 120_000,
  });
}

export function verifyAuthorizationFields(
  obj: {
    ownerId: string;
    ownerType: string;
    resourceId: string;
    resourceType: string;
    permissionTypes: string[];
    authorizationKey?: string;
  },
  expected: {
    ownerId: string;
    ownerType: string;
    resourceId: string;
    resourceType: string;
    permissionTypes: string[];
    authorizationKey?: string;
  },
) {
  assertRequiredFields(obj, authorizedComponentRequiredFields);
  assertEqualsForKeys(
    obj,
    expected,
    authorizationRequiredFieldsWithoutPermissionTypes,
  );
  expect(obj.permissionTypes.sort()).toEqual(expected.permissionTypes.sort());
}

export async function expectAuthorizationCanNotBeFound(
  request: APIRequestContext,
  authorizationKey: string,
) {
  await expect(async () => {
    const statusRes = await request.get(
      buildUrl('/authorizations/{authorizationKey}', {authorizationKey}),
      {
        headers: jsonHeaders(),
      },
    );
    await assertStatusCode(statusRes, 404);
  }).toPass({
    intervals: [5_000, 10_000, 15_000, 25_000, 35_000],
    timeout: 120_000,
  });
}

/**
 * Grants a user permissions on user tasks, either for one task key
 * (`resourceId`) or for tasks whose `assignee`, `candidateUsers` or
 * `candidateGroups` match the user (`resourcePropertyName`). Returns the
 * authorization key for cleanup.
 */
export async function grantUserTaskAuthorization(
  request: APIRequestContext,
  username: string,
  target: {resourceId: string} | {resourcePropertyName: string},
  permissionTypes: string[] = ['READ'],
): Promise<string> {
  return createComponentAuthorization(request, {
    ownerId: username,
    ownerType: 'USER',
    resourceType: 'USER_TASK',
    permissionTypes,
    ...target,
  });
}

/**
 * Creates a user holding `permissionTypes` on one process definition id, or no
 * grant at all when the list is empty, and returns it with its basic-auth token.
 */
export async function createUserWithProcessDefinitionGrant(
  request: APIRequestContext,
  resourceId: string,
  permissionTypes: string[],
): Promise<
  [{username: string; name: string; email: string; password: string}, string]
> {
  const user = await createUser(request);
  if (permissionTypes.length > 0) {
    await createComponentAuthorization(request, {
      ownerId: user.username,
      ownerType: 'USER',
      resourceId,
      resourceType: 'PROCESS_DEFINITION',
      permissionTypes,
    });
  }
  return [user, encode(`${user.username}:${user.password}`)];
}

/**
 * Waits until a new user can sign in with the given component access. A user
 * and its grants take effect asynchronously, so a UI login right after
 * creating them can be refused or land on the no-access page.
 */
export async function waitUntilUserHasComponentAccess(
  request: APIRequestContext,
  user: {username: string; password: string},
  component = '*',
): Promise<void> {
  await expect(async () => {
    const res = await request.get(buildUrl('/authentication/me'), {
      headers: jsonHeaders(encode(`${user.username}:${user.password}`)),
    });
    await assertStatusCode(res, 200);
    expect((await res.json()).authorizedComponents).toContain(component);
  }).toPass(defaultAssertionOptions);
}
