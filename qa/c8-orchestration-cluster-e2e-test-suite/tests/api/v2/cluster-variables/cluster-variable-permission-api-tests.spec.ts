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
  assertUnauthorizedRequest,
  buildUrl,
  jsonHeaders,
} from '../../../../utils/http';
import {CREATE_CLUSTER_VARIABLE} from '../../../../utils/beans/requestBeans';
import {
  defaultAssertionOptions,
  extendedAssertionOptions,
} from '../../../../utils/constants';
import {
  cleanupGlobalClusterVariables,
  cleanupTenantClusterVariables,
} from '../../../../utils/clusterVariablesCleanup';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {
  createComponentAuthorization,
  createGlobalClusterVariable,
  createTenant,
  createTenantClusterVariable,
  createUserWithResourceGrant,
  type UserWithToken,
} from '@requestHelpers';
import {validateResponse} from 'json-body-assertions';

const GLOBAL_VARIABLES_ENDPOINT = '/cluster-variables/global';
const GLOBAL_VARIABLE_ENDPOINT = '/cluster-variables/global/{name}';
const TENANT_VARIABLES_ENDPOINT = '/cluster-variables/tenants/{tenantId}';
const TENANT_VARIABLE_ENDPOINT = '/cluster-variables/tenants/{tenantId}/{name}';
const SEARCH_ENDPOINT = '/cluster-variables/search';

const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform operation 'READ' on resource 'CLUSTER_VARIABLE'";
const commandForbiddenDetail = (permission: 'CREATE' | 'UPDATE' | 'DELETE') =>
  `Insufficient permissions to perform operation '${permission}' on resource 'CLUSTER_VARIABLE'`;

const searchVariableNames = async (
  request: APIRequestContext,
  names: string[],
  token?: string,
): Promise<string[]> => {
  const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
    headers: jsonHeaders(token),
    data: {filter: {name: {$in: names}}},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
    res,
  );
  const body = await res.json();
  expect(body.page.totalItems).toBe(body.items.length);
  return body.items.map((item: {name: string}) => item.name).sort();
};

const expectVariableUnchanged = async (
  request: APIRequestContext,
  path: typeof GLOBAL_VARIABLE_ENDPOINT | typeof TENANT_VARIABLE_ENDPOINT,
  url: string,
  expectedValue: unknown,
) => {
  const res = await request.get(url, {headers: jsonHeaders()});
  await assertStatusCode(res, 200);
  await validateResponse({path, method: 'GET', status: '200'}, res);
  expect(JSON.parse((await res.json()).value)).toEqual(expectedValue);
};

test.describe('Cluster Variable Permission API', () => {
  const readableVariable = CREATE_CLUSTER_VARIABLE();
  const globalVariable = CREATE_CLUSTER_VARIABLE();
  const tenantVariable = CREATE_CLUSTER_VARIABLE();
  const allNames = [
    readableVariable.name,
    globalVariable.name,
    tenantVariable.name,
  ];

  let tenantId: string;
  let userWithoutPermissions: UserWithToken;
  let userWithReadOnOneVariable: UserWithToken;

  test.beforeAll(async ({request}) => {
    tenantId = (await createTenant(request)).tenantId;
    await createGlobalClusterVariable(
      request,
      {},
      'readable',
      readableVariable,
    );
    await createGlobalClusterVariable(request, {}, 'global', globalVariable);
    await createTenantClusterVariable(
      request,
      {},
      'tenant',
      tenantId,
      tenantVariable,
    );

    userWithoutPermissions = await createUserWithResourceGrant(request);
    userWithReadOnOneVariable = await createUserWithResourceGrant(request);
    await createComponentAuthorization(request, {
      ownerId: userWithReadOnOneVariable.username,
      ownerType: 'USER',
      resourceId: readableVariable.name,
      resourceType: 'CLUSTER_VARIABLE',
      permissionTypes: ['READ'],
    });

    await expect(async () => {
      expect(await searchVariableNames(request, allNames)).toEqual(
        [...allNames].sort(),
      );
    }).toPass(extendedAssertionOptions);
  });

  test.afterAll(async ({request}) => {
    await cleanupGlobalClusterVariables(request, [
      readableVariable.name,
      globalVariable.name,
    ]);
    if (tenantId) {
      await cleanupTenantClusterVariables(request, [
        {tenantId, name: tenantVariable.name},
      ]);
      await request.delete(buildUrl('/tenants/{tenantId}', {tenantId}), {
        headers: jsonHeaders(),
      });
    }
    await cleanupUsers(
      request,
      [userWithoutPermissions, userWithReadOnOneVariable]
        .filter(Boolean)
        .map((user) => user.username),
    );
  });

  test('Create global cluster variable - forbidden without CREATE permission', async ({
    request,
  }) => {
    // given
    const data = CREATE_CLUSTER_VARIABLE();

    await expect(async () => {
      // when
      const res = await request.post(buildUrl(GLOBAL_VARIABLES_ENDPOINT), {
        headers: jsonHeaders(userWithoutPermissions.token),
        data,
      });

      // then
      // Requires CREATE on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, commandForbiddenDetail('CREATE'));
    }).toPass(defaultAssertionOptions);
  });

  test('Create tenant cluster variable - forbidden without CREATE permission', async ({
    request,
  }) => {
    // given
    const data = CREATE_CLUSTER_VARIABLE();

    await expect(async () => {
      // when
      const res = await request.post(
        buildUrl(TENANT_VARIABLES_ENDPOINT, {tenantId}),
        {headers: jsonHeaders(userWithoutPermissions.token), data},
      );

      // then
      // Requires CREATE on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, commandForbiddenDetail('CREATE'));
    }).toPass(defaultAssertionOptions);
  });

  test('Update global cluster variable - forbidden without UPDATE permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(GLOBAL_VARIABLE_ENDPOINT, {name: globalVariable.name});

    await expect(async () => {
      // when
      const res = await request.put(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
        data: {value: 'forbidden-update'},
      });

      // then
      // Requires UPDATE on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, commandForbiddenDetail('UPDATE'));
      await expectVariableUnchanged(
        request,
        GLOBAL_VARIABLE_ENDPOINT,
        url,
        globalVariable.value,
      );
    }).toPass(defaultAssertionOptions);
  });

  test('Update tenant cluster variable - forbidden without UPDATE permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(TENANT_VARIABLE_ENDPOINT, {
      tenantId,
      name: tenantVariable.name,
    });

    await expect(async () => {
      // when
      const res = await request.put(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
        data: {value: 'forbidden-update'},
      });

      // then
      // Requires UPDATE on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, commandForbiddenDetail('UPDATE'));
      await expectVariableUnchanged(
        request,
        TENANT_VARIABLE_ENDPOINT,
        url,
        tenantVariable.value,
      );
    }).toPass(defaultAssertionOptions);
  });

  test('Delete global cluster variable - forbidden without DELETE permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(GLOBAL_VARIABLE_ENDPOINT, {name: globalVariable.name});

    await expect(async () => {
      // when
      const res = await request.delete(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
      });

      // then
      // Requires DELETE on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, commandForbiddenDetail('DELETE'));
      await expectVariableUnchanged(
        request,
        GLOBAL_VARIABLE_ENDPOINT,
        url,
        globalVariable.value,
      );
    }).toPass(defaultAssertionOptions);
  });

  test('Delete tenant cluster variable - forbidden without DELETE permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(TENANT_VARIABLE_ENDPOINT, {
      tenantId,
      name: tenantVariable.name,
    });

    await expect(async () => {
      // when
      const res = await request.delete(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
      });

      // then
      // Requires DELETE on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, commandForbiddenDetail('DELETE'));
      await expectVariableUnchanged(
        request,
        TENANT_VARIABLE_ENDPOINT,
        url,
        tenantVariable.value,
      );
    }).toPass(defaultAssertionOptions);
  });

  test('Get global cluster variable - forbidden without READ permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(GLOBAL_VARIABLE_ENDPOINT, {name: globalVariable.name});

    await expect(async () => {
      // when
      const res = await request.get(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
      });

      // then
      // Requires READ on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Get tenant cluster variable - forbidden without READ permission', async ({
    request,
  }) => {
    // given
    const url = buildUrl(TENANT_VARIABLE_ENDPOINT, {
      tenantId,
      name: tenantVariable.name,
    });

    await expect(async () => {
      // when
      const res = await request.get(url, {
        headers: jsonHeaders(userWithoutPermissions.token),
      });

      // then
      // Requires READ on CLUSTER_VARIABLE for the variable name.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Search cluster variables - filtered out without READ permission', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const names = await searchVariableNames(
        request,
        allNames,
        userWithoutPermissions.token,
      );

      // then
      // Search requires READ on CLUSTER_VARIABLE; without it the variables are
      // filtered from the result instead of rejected.
      expect(names).toEqual([]);
    }).toPass(defaultAssertionOptions);
  });

  test('Read cluster variables - READ on one variable covers only that variable', async ({
    request,
  }) => {
    // given
    const {token} = userWithReadOnOneVariable;

    await expect(async () => {
      // when
      const readable = await request.get(
        buildUrl(GLOBAL_VARIABLE_ENDPOINT, {name: readableVariable.name}),
        {headers: jsonHeaders(token)},
      );
      const unreadable = await request.get(
        buildUrl(GLOBAL_VARIABLE_ENDPOINT, {name: globalVariable.name}),
        {headers: jsonHeaders(token)},
      );
      const names = await searchVariableNames(request, allNames, token);

      // then
      // READ on CLUSTER_VARIABLE is granted for a single variable name.
      await assertStatusCode(readable, 200);
      await validateResponse(
        {path: GLOBAL_VARIABLE_ENDPOINT, method: 'GET', status: '200'},
        readable,
      );
      expect((await readable.json()).name).toBe(readableVariable.name);
      await assertForbiddenRequest(unreadable, READ_FORBIDDEN_DETAIL);
      expect(names).toEqual([readableVariable.name]);
    }).toPass(defaultAssertionOptions);
  });

  // eslint-disable-next-line playwright/expect-expect
  test('Get global cluster variable - unauthorized without credentials', async ({
    request,
  }) => {
    // given
    const url = buildUrl(GLOBAL_VARIABLE_ENDPOINT, {name: globalVariable.name});

    // when
    const res = await request.get(url, {headers: {}});

    // then
    // Authentication is checked before any CLUSTER_VARIABLE permission.
    await assertUnauthorizedRequest(res);
  });
});
