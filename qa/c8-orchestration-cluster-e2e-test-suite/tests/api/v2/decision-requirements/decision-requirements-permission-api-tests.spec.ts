/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {randomUUID} from 'node:crypto';
import {expect, test} from '@playwright/test';
import {assertForbiddenRequest, assertStatusCode} from '../../../../utils/http';
import {validateResponse} from '../../../../json-body-assertions';
import {defaultAssertionOptions} from '../../../../utils/constants';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {
  createComponentAuthorization,
  deployUniqueDecisionRequirements,
  getDecisionRequirements,
  getDecisionRequirementsXml,
  createUserWithResourceGrant,
  type UserWithToken,
  searchDecisionRequirementsById,
} from '@requestHelpers';

const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform operation 'READ' on resource 'DECISION_REQUIREMENTS_DEFINITION'";

test.describe.serial('Decision Requirements Permission API - Forbidden', () => {
  const suffix = randomUUID().slice(0, 8);
  // The partially authorized user may read this decision requirements definition only.
  const readableDrdId = `drd-perm-readable-${suffix}`;
  // No restricted user may read this decision requirements definition.
  const restrictedDrdId = `drd-perm-restricted-${suffix}`;

  let readableDrdKey: string;
  let restrictedDrdKey: string;

  let userWithoutPermissions: UserWithToken;
  let userWithReadPermission: UserWithToken;

  test.beforeAll(async ({request}) => {
    readableDrdKey = await deployUniqueDecisionRequirements(
      readableDrdId,
      `drd-perm-readable-decision-${suffix}`,
    );
    restrictedDrdKey = await deployUniqueDecisionRequirements(
      restrictedDrdId,
      `drd-perm-restricted-decision-${suffix}`,
    );

    userWithoutPermissions = await createUserWithResourceGrant(request);

    userWithReadPermission = await createUserWithResourceGrant(request);
    await createComponentAuthorization(request, {
      ownerId: userWithReadPermission.username,
      ownerType: 'USER',
      resourceId: readableDrdId,
      resourceType: 'DECISION_REQUIREMENTS_DEFINITION',
      permissionTypes: ['READ'],
    });
  });

  test.afterAll(async ({request}) => {
    if (userWithoutPermissions)
      await cleanupUsers(request, [userWithoutPermissions.username]);
    if (userWithReadPermission)
      await cleanupUsers(request, [userWithReadPermission.username]);
  });

  test('Search decision requirements - filtered out without READ permission', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const adminBody = await searchDecisionRequirementsById(
        request,
        readableDrdId,
      );
      expect(adminBody.page.totalItems).toBe(1);

      // when
      const body = await searchDecisionRequirementsById(
        request,
        readableDrdId,
        userWithoutPermissions.token,
      );

      // then
      // Search requires READ on DECISION_REQUIREMENTS_DEFINITION; without it the
      // decision requirements are filtered from the result instead of rejected.
      expect(body.items).toHaveLength(0);
      expect(body.page.totalItems).toBe(0);
    }).toPass(defaultAssertionOptions);
  });

  test('Search decision requirements - only readable decision requirements returned', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const adminBody = await searchDecisionRequirementsById(
        request,
        restrictedDrdId,
      );
      expect(adminBody.page.totalItems).toBe(1);

      // when
      const readableBody = await searchDecisionRequirementsById(
        request,
        readableDrdId,
        userWithReadPermission.token,
      );
      const restrictedBody = await searchDecisionRequirementsById(
        request,
        restrictedDrdId,
        userWithReadPermission.token,
      );

      // then
      // READ is granted on the readable decision requirements only, so the
      // restricted ones are filtered out.
      expect(readableBody.page.totalItems).toBe(1);
      expect(readableBody.items[0].decisionRequirementsKey).toBe(
        readableDrdKey,
      );
      expect(restrictedBody.items).toHaveLength(0);
      expect(restrictedBody.page.totalItems).toBe(0);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision requirements - forbidden without READ permission', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionRequirementsKey = readableDrdKey;

      // when
      const res = await getDecisionRequirements(
        request,
        decisionRequirementsKey,
        userWithoutPermissions.token,
      );

      // then
      // Get by key requires READ on DECISION_REQUIREMENTS_DEFINITION and rejects
      // with 403 when it is missing.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision requirements - allowed with READ on that decision requirements', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionRequirementsKey = readableDrdKey;

      // when
      const res = await getDecisionRequirements(
        request,
        decisionRequirementsKey,
        userWithReadPermission.token,
      );

      // then
      // READ granted on this decision requirements id allows reading it.
      await assertStatusCode(res, 200);
      await validateResponse(
        {
          path: '/decision-requirements/{decisionRequirementsKey}',
          method: 'GET',
          status: '200',
        },
        res,
      );
      const body = await res.json();
      expect(body.decisionRequirementsId).toBe(readableDrdId);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision requirements - forbidden when READ is granted on other decision requirements only', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionRequirementsKey = restrictedDrdKey;

      // when
      const res = await getDecisionRequirements(
        request,
        decisionRequirementsKey,
        userWithReadPermission.token,
      );

      // then
      // The permission is checked against the decision requirements id, so read
      // access to the readable one does not extend to the restricted one.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision requirements XML - forbidden without READ permission', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionRequirementsKey = readableDrdKey;

      // when
      const res = await getDecisionRequirementsXml(
        request,
        decisionRequirementsKey,
        userWithoutPermissions.token,
      );

      // then
      // The XML is resolved through the same get by key, which requires READ on
      // DECISION_REQUIREMENTS_DEFINITION and rejects with 403.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision requirements XML - allowed with READ on that decision requirements', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionRequirementsKey = readableDrdKey;

      // when
      const res = await getDecisionRequirementsXml(
        request,
        decisionRequirementsKey,
        userWithReadPermission.token,
      );

      // then
      // READ granted on this decision requirements id allows reading its XML.
      await assertStatusCode(res, 200);
      expect(await res.text()).toContain(`id="${readableDrdId}"`);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision requirements XML - forbidden when READ is granted on other decision requirements only', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionRequirementsKey = restrictedDrdKey;

      // when
      const res = await getDecisionRequirementsXml(
        request,
        decisionRequirementsKey,
        userWithReadPermission.token,
      );

      // then
      // The XML lookup checks READ against the decision requirements id, so read
      // access to the readable one does not extend to the restricted one.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });
});
