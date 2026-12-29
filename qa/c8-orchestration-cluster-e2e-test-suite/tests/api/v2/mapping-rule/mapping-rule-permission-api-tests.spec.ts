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
import {CREATE_NEW_MAPPING_RULE} from '../../../../utils/beans/requestBeans';
import {
  defaultAssertionOptions,
  extendedAssertionOptions,
} from '../../../../utils/constants';
import {cleanupMappingRules} from '../../../../utils/mappingRuleCleanup';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {
  createComponentAuthorization,
  createMappingRule,
  createUserWithResourceGrant,
  type UserWithToken,
} from '@requestHelpers';
import {validateResponse} from 'json-body-assertions';

type MappingRule = ReturnType<typeof CREATE_NEW_MAPPING_RULE>;

const MAPPING_RULES_ENDPOINT = '/mapping-rules';
const MAPPING_RULE_ENDPOINT = '/mapping-rules/{mappingRuleId}';
const SEARCH_ENDPOINT = '/mapping-rules/search';

const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform operation 'READ' on resource 'MAPPING_RULE'";
const commandForbiddenDetail = (permission: 'CREATE' | 'UPDATE' | 'DELETE') =>
  `Insufficient permissions to perform operation '${permission}' on resource 'MAPPING_RULE'`;

const searchMappingRuleIds = async (
  request: APIRequestContext,
  mappingRuleId: string,
  token?: string,
): Promise<string[]> => {
  const res = await request.post(buildUrl(SEARCH_ENDPOINT), {
    headers: jsonHeaders(token),
    data: {filter: {mappingRuleId}},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: SEARCH_ENDPOINT, method: 'POST', status: '200'},
    res,
  );
  const body = await res.json();
  expect(body.page.totalItems).toBe(body.items.length);
  return body.items.map((item: {mappingRuleId: string}) => item.mappingRuleId);
};

const expectMappingRuleReadable = async (
  request: APIRequestContext,
  mappingRule: MappingRule,
  token?: string,
) => {
  const res = await request.get(
    buildUrl(MAPPING_RULE_ENDPOINT, {mappingRuleId: mappingRule.mappingRuleId}),
    {headers: jsonHeaders(token)},
  );
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: MAPPING_RULE_ENDPOINT, method: 'GET', status: '200'},
    res,
  );
  expect(await res.json()).toMatchObject(mappingRule);
};

test.describe('Mapping Rule Permission API', () => {
  const forbiddenMappingRule = CREATE_NEW_MAPPING_RULE();

  let grantedRule: MappingRule;
  let restrictedRule: MappingRule;
  let userWithoutPermissions: UserWithToken;
  let userWithGrantOnOneRule: UserWithToken;

  test.beforeAll(async ({request}) => {
    grantedRule = await createMappingRule(request);
    restrictedRule = await createMappingRule(request);

    userWithoutPermissions = await createUserWithResourceGrant(request);
    userWithGrantOnOneRule = await createUserWithResourceGrant(request);
    await createComponentAuthorization(request, {
      ownerId: userWithGrantOnOneRule.username,
      ownerType: 'USER',
      resourceId: grantedRule.mappingRuleId,
      resourceType: 'MAPPING_RULE',
      permissionTypes: ['READ', 'DELETE'],
    });

    await expect(async () => {
      for (const {mappingRuleId} of [grantedRule, restrictedRule]) {
        expect(await searchMappingRuleIds(request, mappingRuleId)).toEqual([
          mappingRuleId,
        ]);
      }
    }).toPass(extendedAssertionOptions);
  });

  test.afterAll(async ({request}) => {
    await cleanupMappingRules(
      request,
      [grantedRule, restrictedRule, forbiddenMappingRule]
        .filter(Boolean)
        .map((rule) => rule.mappingRuleId),
    );
    await cleanupUsers(
      request,
      [userWithoutPermissions, userWithGrantOnOneRule]
        .filter(Boolean)
        .map((user) => user.username),
    );
  });

  test('Create mapping rule - forbidden without CREATE permission', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const res = await request.post(buildUrl(MAPPING_RULES_ENDPOINT), {
        headers: jsonHeaders(userWithoutPermissions.token),
        data: forbiddenMappingRule,
      });

      // then
      // Requires CREATE on MAPPING_RULE.
      await assertForbiddenRequest(res, commandForbiddenDetail('CREATE'));
    }).toPass(defaultAssertionOptions);
  });

  test('Update mapping rule - forbidden without UPDATE permission', async ({
    request,
  }) => {
    // given
    const {mappingRuleId} = restrictedRule;
    const {claimName, claimValue, name} = CREATE_NEW_MAPPING_RULE();

    await expect(async () => {
      // when
      const res = await request.put(
        buildUrl(MAPPING_RULE_ENDPOINT, {mappingRuleId}),
        {
          headers: jsonHeaders(userWithoutPermissions.token),
          data: {claimName, claimValue, name},
        },
      );

      // then
      // Requires UPDATE on MAPPING_RULE for the mapping rule id.
      await assertForbiddenRequest(res, commandForbiddenDetail('UPDATE'));
      await expectMappingRuleReadable(request, restrictedRule);
    }).toPass(defaultAssertionOptions);
  });

  test('Delete mapping rule - forbidden without DELETE permission', async ({
    request,
  }) => {
    // given
    const {mappingRuleId} = restrictedRule;

    await expect(async () => {
      // when
      const res = await request.delete(
        buildUrl(MAPPING_RULE_ENDPOINT, {mappingRuleId}),
        {headers: jsonHeaders(userWithoutPermissions.token)},
      );

      // then
      // Requires DELETE on MAPPING_RULE for all resources (*).
      await assertForbiddenRequest(res, commandForbiddenDetail('DELETE'));
      await expectMappingRuleReadable(request, restrictedRule);
    }).toPass(defaultAssertionOptions);
  });

  test('Delete mapping rule - forbidden with DELETE on only that mapping rule', async ({
    request,
  }) => {
    // given
    const {mappingRuleId} = grantedRule;
    const {token} = userWithGrantOnOneRule;
    await expect(async () => {
      await expectMappingRuleReadable(request, grantedRule, token);
    }).toPass(defaultAssertionOptions);

    await expect(async () => {
      // when
      const res = await request.delete(
        buildUrl(MAPPING_RULE_ENDPOINT, {mappingRuleId}),
        {headers: jsonHeaders(token)},
      );

      // then
      // Requires DELETE on MAPPING_RULE for all resources (*); a grant on the
      // mapping rule id is not enough.
      await assertForbiddenRequest(res, commandForbiddenDetail('DELETE'));
      await expectMappingRuleReadable(request, grantedRule);
    }).toPass(defaultAssertionOptions);
  });

  test('Get mapping rule - forbidden without READ permission', async ({
    request,
  }) => {
    // given
    const {mappingRuleId} = restrictedRule;

    await expect(async () => {
      // when
      const res = await request.get(
        buildUrl(MAPPING_RULE_ENDPOINT, {mappingRuleId}),
        {headers: jsonHeaders(userWithoutPermissions.token)},
      );

      // then
      // Requires READ on MAPPING_RULE for the mapping rule id.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Search mapping rules - filtered out without READ permission', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const ids = await searchMappingRuleIds(
        request,
        restrictedRule.mappingRuleId,
        userWithoutPermissions.token,
      );

      // then
      // Search requires READ on MAPPING_RULE; without it the mapping rules are
      // filtered from the result instead of rejected.
      expect(ids).toEqual([]);
    }).toPass(defaultAssertionOptions);
  });

  test('Read mapping rules - READ on one mapping rule covers only that mapping rule', async ({
    request,
  }) => {
    // given
    const {token} = userWithGrantOnOneRule;

    await expect(async () => {
      // when
      const unreadable = await request.get(
        buildUrl(MAPPING_RULE_ENDPOINT, {
          mappingRuleId: restrictedRule.mappingRuleId,
        }),
        {headers: jsonHeaders(token)},
      );
      const grantedIds = await searchMappingRuleIds(
        request,
        grantedRule.mappingRuleId,
        token,
      );
      const restrictedIds = await searchMappingRuleIds(
        request,
        restrictedRule.mappingRuleId,
        token,
      );

      // then
      // READ on MAPPING_RULE is granted for a single mapping rule id.
      await expectMappingRuleReadable(request, grantedRule, token);
      await assertForbiddenRequest(unreadable, READ_FORBIDDEN_DETAIL);
      expect(grantedIds).toEqual([grantedRule.mappingRuleId]);
      expect(restrictedIds).toEqual([]);
    }).toPass(defaultAssertionOptions);
  });
});
