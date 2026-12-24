/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {randomUUID} from 'node:crypto';
import {expect, test} from '@playwright/test';
import {
  assertForbiddenRequest,
  assertStatusCode,
  encode,
} from '../../../../utils/http';
import {validateResponse} from '../../../../json-body-assertions';
import {defaultAssertionOptions} from '../../../../utils/constants';
import {cleanupUsers} from '../../../../utils/usersCleanup';
import {
  createComponentAuthorization,
  createUser,
  deleteDecisionInstance,
  deleteDecisionInstancesBatch,
  deployAndEvaluateUniqueDecision,
  getDecisionEvaluationKey,
  getDecisionInstance,
  grantUserResourceAuthorization,
  searchDecisionInstancesByDecisionDefinitionId,
} from '@requestHelpers';

const READ_FORBIDDEN_DETAIL =
  "Unauthorized to perform operation 'READ_DECISION_INSTANCE' on resource 'DECISION_DEFINITION'";
const DELETE_FORBIDDEN_DETAIL =
  "Insufficient permissions to perform operation 'DELETE_DECISION_INSTANCE' on resource 'DECISION_DEFINITION'";
const BATCH_DELETE_FORBIDDEN_DETAIL =
  "Insufficient permissions to perform operation 'CREATE_BATCH_OPERATION_DELETE_DECISION_INSTANCE' on resource 'BATCH'";

type TestUser = {
  username: string;
  name: string;
  email: string;
  password: string;
};

test.describe.serial('Decision Instance Permission API - Forbidden', () => {
  const suffix = randomUUID().slice(0, 8);
  // The partially authorized user may read instances of this decision only.
  const readableDecisionId = `di-perm-readable-${suffix}`;
  // No restricted user may read instances of this decision.
  const restrictedDecisionId = `di-perm-restricted-${suffix}`;

  let readableInstanceKey: string;
  let restrictedInstanceKey: string;

  let userWithoutPermissions: TestUser;
  let userWithoutPermissionsToken: string;
  let userWithReadInstancePermission: TestUser;
  let userWithReadInstancePermissionToken: string;
  let userWithReadDefinitionPermission: TestUser;
  let userWithReadDefinitionPermissionToken: string;

  test.beforeAll(async ({request}) => {
    readableInstanceKey = await deployAndEvaluateUniqueDecision(
      request,
      readableDecisionId,
    );
    restrictedInstanceKey = await deployAndEvaluateUniqueDecision(
      request,
      restrictedDecisionId,
    );

    userWithoutPermissions = await createUser(request);
    await grantUserResourceAuthorization(request, userWithoutPermissions);
    userWithoutPermissionsToken = encode(
      `${userWithoutPermissions.username}:${userWithoutPermissions.password}`,
    );

    userWithReadInstancePermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithReadInstancePermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithReadInstancePermission.username,
      ownerType: 'USER',
      resourceId: readableDecisionId,
      resourceType: 'DECISION_DEFINITION',
      permissionTypes: ['READ_DECISION_INSTANCE'],
    });
    userWithReadInstancePermissionToken = encode(
      `${userWithReadInstancePermission.username}:${userWithReadInstancePermission.password}`,
    );

    userWithReadDefinitionPermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithReadDefinitionPermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithReadDefinitionPermission.username,
      ownerType: 'USER',
      resourceId: readableDecisionId,
      resourceType: 'DECISION_DEFINITION',
      permissionTypes: ['READ_DECISION_DEFINITION'],
    });
    userWithReadDefinitionPermissionToken = encode(
      `${userWithReadDefinitionPermission.username}:${userWithReadDefinitionPermission.password}`,
    );
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(request, [
      userWithoutPermissions.username,
      userWithReadInstancePermission.username,
      userWithReadDefinitionPermission.username,
    ]);
  });

  test('Search decision instances - filtered out without READ_DECISION_INSTANCE permission', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const adminBody = await searchDecisionInstancesByDecisionDefinitionId(
        request,
        readableDecisionId,
      );
      expect(adminBody.page.totalItems).toBe(1);

      // when
      const body = await searchDecisionInstancesByDecisionDefinitionId(
        request,
        readableDecisionId,
        userWithoutPermissionsToken,
      );

      // then
      // Search requires READ_DECISION_INSTANCE on DECISION_DEFINITION; without
      // it the decision instance is filtered from the result instead of rejected.
      expect(body.items).toHaveLength(0);
      expect(body.page.totalItems).toBe(0);
    }).toPass(defaultAssertionOptions);
  });

  test('Search decision instances - only instances of readable decisions returned', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const adminBody = await searchDecisionInstancesByDecisionDefinitionId(
        request,
        restrictedDecisionId,
      );
      expect(adminBody.page.totalItems).toBe(1);

      // when
      const readableBody = await searchDecisionInstancesByDecisionDefinitionId(
        request,
        readableDecisionId,
        userWithReadInstancePermissionToken,
      );
      const restrictedBody =
        await searchDecisionInstancesByDecisionDefinitionId(
          request,
          restrictedDecisionId,
          userWithReadInstancePermissionToken,
        );

      // then
      // READ_DECISION_INSTANCE is granted on the readable decision only, so
      // instances of the restricted decision are filtered out.
      expect(readableBody.page.totalItems).toBe(1);
      expect(readableBody.items[0].decisionEvaluationInstanceKey).toBe(
        readableInstanceKey,
      );
      expect(restrictedBody.items).toHaveLength(0);
      expect(restrictedBody.page.totalItems).toBe(0);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision instance - forbidden without READ_DECISION_INSTANCE permission', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationInstanceKey = readableInstanceKey;

      // when
      const res = await getDecisionInstance(
        request,
        decisionEvaluationInstanceKey,
        userWithoutPermissionsToken,
      );

      // then
      // Get by key requires READ_DECISION_INSTANCE on DECISION_DEFINITION and
      // rejects with 403 when it is missing.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision instance - allowed with READ_DECISION_INSTANCE on its decision', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationInstanceKey = readableInstanceKey;

      // when
      const res = await getDecisionInstance(
        request,
        decisionEvaluationInstanceKey,
        userWithReadInstancePermissionToken,
      );

      // then
      // READ_DECISION_INSTANCE granted on the decision allows reading its instances.
      await assertStatusCode(res, 200);
      await validateResponse(
        {
          path: '/decision-instances/{decisionEvaluationInstanceKey}',
          method: 'GET',
          status: '200',
        },
        res,
      );
      const body = await res.json();
      expect(body.decisionEvaluationInstanceKey).toBe(readableInstanceKey);
      expect(body.decisionDefinitionId).toBe(readableDecisionId);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision instance - forbidden when READ_DECISION_INSTANCE is granted on another decision only', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationInstanceKey = restrictedInstanceKey;

      // when
      const res = await getDecisionInstance(
        request,
        decisionEvaluationInstanceKey,
        userWithReadInstancePermissionToken,
      );

      // then
      // The permission is checked against the instance's decision definition id,
      // so access to the readable decision does not extend to the restricted one.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Get decision instance - forbidden with READ_DECISION_DEFINITION only', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationInstanceKey = readableInstanceKey;

      // when
      const res = await getDecisionInstance(
        request,
        decisionEvaluationInstanceKey,
        userWithReadDefinitionPermissionToken,
      );

      // then
      // Read access to the decision definition does not grant
      // READ_DECISION_INSTANCE, so reading its instances is still rejected with 403.
      await assertForbiddenRequest(res, READ_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });
});

test.describe.serial('Decision Instance Deletion Permission API', () => {
  const suffix = randomUUID().slice(0, 8);
  const deletableDecisionId = `di-del-perm-deletable-${suffix}`;
  const restrictedDecisionId = `di-del-perm-restricted-${suffix}`;
  // Matches no decision instance, so the batch operation deletes nothing.
  const batchFilter = {decisionDefinitionId: `di-del-perm-batch-${suffix}`};

  let userWithDeleteInstancePermission: TestUser;
  let userWithDeleteInstancePermissionToken: string;
  let userWithReadInstancePermission: TestUser;
  let userWithReadInstancePermissionToken: string;
  let userWithDeleteProcessInstanceBatchPermission: TestUser;
  let userWithDeleteProcessInstanceBatchPermissionToken: string;
  let userWithDeleteDecisionInstanceBatchPermission: TestUser;
  let userWithDeleteDecisionInstanceBatchPermissionToken: string;
  let userWithCreateBatchPermission: TestUser;
  let userWithCreateBatchPermissionToken: string;

  test.beforeAll(async ({request}) => {
    await deployAndEvaluateUniqueDecision(request, deletableDecisionId);
    await deployAndEvaluateUniqueDecision(request, restrictedDecisionId);

    userWithDeleteInstancePermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithDeleteInstancePermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithDeleteInstancePermission.username,
      ownerType: 'USER',
      resourceId: deletableDecisionId,
      resourceType: 'DECISION_DEFINITION',
      permissionTypes: ['DELETE_DECISION_INSTANCE'],
    });
    userWithDeleteInstancePermissionToken = encode(
      `${userWithDeleteInstancePermission.username}:${userWithDeleteInstancePermission.password}`,
    );

    userWithReadInstancePermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithReadInstancePermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithReadInstancePermission.username,
      ownerType: 'USER',
      resourceId: deletableDecisionId,
      resourceType: 'DECISION_DEFINITION',
      permissionTypes: ['READ_DECISION_INSTANCE'],
    });
    userWithReadInstancePermissionToken = encode(
      `${userWithReadInstancePermission.username}:${userWithReadInstancePermission.password}`,
    );

    userWithDeleteProcessInstanceBatchPermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithDeleteProcessInstanceBatchPermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithDeleteProcessInstanceBatchPermission.username,
      ownerType: 'USER',
      resourceId: '*',
      resourceType: 'BATCH',
      permissionTypes: ['CREATE_BATCH_OPERATION_DELETE_PROCESS_INSTANCE'],
    });
    userWithDeleteProcessInstanceBatchPermissionToken = encode(
      `${userWithDeleteProcessInstanceBatchPermission.username}:${userWithDeleteProcessInstanceBatchPermission.password}`,
    );

    userWithDeleteDecisionInstanceBatchPermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithDeleteDecisionInstanceBatchPermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithDeleteDecisionInstanceBatchPermission.username,
      ownerType: 'USER',
      resourceId: '*',
      resourceType: 'BATCH',
      permissionTypes: ['CREATE_BATCH_OPERATION_DELETE_DECISION_INSTANCE'],
    });
    userWithDeleteDecisionInstanceBatchPermissionToken = encode(
      `${userWithDeleteDecisionInstanceBatchPermission.username}:${userWithDeleteDecisionInstanceBatchPermission.password}`,
    );

    userWithCreateBatchPermission = await createUser(request);
    await grantUserResourceAuthorization(
      request,
      userWithCreateBatchPermission,
    );
    await createComponentAuthorization(request, {
      ownerId: userWithCreateBatchPermission.username,
      ownerType: 'USER',
      resourceId: '*',
      resourceType: 'BATCH',
      permissionTypes: ['CREATE'],
    });
    userWithCreateBatchPermissionToken = encode(
      `${userWithCreateBatchPermission.username}:${userWithCreateBatchPermission.password}`,
    );
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(request, [
      userWithDeleteInstancePermission.username,
      userWithReadInstancePermission.username,
      userWithDeleteProcessInstanceBatchPermission.username,
      userWithDeleteDecisionInstanceBatchPermission.username,
      userWithCreateBatchPermission.username,
    ]);
  });

  test('Delete decision instance - forbidden when DELETE_DECISION_INSTANCE is granted on another decision only', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationKey = await getDecisionEvaluationKey(
        request,
        restrictedDecisionId,
      );

      // when
      const res = await deleteDecisionInstance(
        request,
        decisionEvaluationKey,
        userWithDeleteInstancePermissionToken,
      );

      // then
      // Deletion requires DELETE_DECISION_INSTANCE on the instance's decision
      // definition id, so the grant on the deletable decision does not apply.
      await assertForbiddenRequest(res, DELETE_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Delete decision instance - forbidden with READ_DECISION_INSTANCE only', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationKey = await getDecisionEvaluationKey(
        request,
        deletableDecisionId,
      );

      // when
      const res = await deleteDecisionInstance(
        request,
        decisionEvaluationKey,
        userWithReadInstancePermissionToken,
      );

      // then
      // Read access to the decision's instances does not grant
      // DELETE_DECISION_INSTANCE.
      await assertForbiddenRequest(res, DELETE_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Delete decision instances (batch) - forbidden with an unrelated batch permission only', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const res = await deleteDecisionInstancesBatch(
        request,
        batchFilter,
        userWithDeleteProcessInstanceBatchPermissionToken,
      );

      // then
      // Without BATCH:CREATE the batch needs
      // BATCH:CREATE_BATCH_OPERATION_DELETE_DECISION_INSTANCE; a permission for
      // another batch operation type does not grant it.
      await assertForbiddenRequest(res, BATCH_DELETE_FORBIDDEN_DETAIL);
    }).toPass(defaultAssertionOptions);
  });

  test('Delete decision instances (batch) - allowed with CREATE_BATCH_OPERATION_DELETE_DECISION_INSTANCE only', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const res = await deleteDecisionInstancesBatch(
        request,
        batchFilter,
        userWithDeleteDecisionInstanceBatchPermissionToken,
      );

      // then
      // BATCH:CREATE_BATCH_OPERATION_DELETE_DECISION_INSTANCE is enough to
      // create the batch operation without BATCH:CREATE.
      await assertStatusCode(res, 200);
      await validateResponse(
        {path: '/decision-instances/deletion', method: 'POST', status: '200'},
        res,
      );
      const body = await res.json();
      expect(body.batchOperationType).toBe('DELETE_DECISION_INSTANCE');
    }).toPass(defaultAssertionOptions);
  });

  test('Delete decision instances (batch) - allowed with BATCH:CREATE only', async ({
    request,
  }) => {
    await expect(async () => {
      // when
      const res = await deleteDecisionInstancesBatch(
        request,
        batchFilter,
        userWithCreateBatchPermissionToken,
      );

      // then
      // BATCH:CREATE covers every batch operation type, so the
      // type-specific CREATE_BATCH_OPERATION_DELETE_DECISION_INSTANCE is not
      // needed.
      await assertStatusCode(res, 200);
      await validateResponse(
        {path: '/decision-instances/deletion', method: 'POST', status: '200'},
        res,
      );
      const body = await res.json();
      expect(body.batchOperationType).toBe('DELETE_DECISION_INSTANCE');
    }).toPass(defaultAssertionOptions);
  });

  test('Delete decision instance - allowed with DELETE_DECISION_INSTANCE on its decision', async ({
    request,
  }) => {
    await expect(async () => {
      // given
      const decisionEvaluationKey = await getDecisionEvaluationKey(
        request,
        deletableDecisionId,
      );

      // when
      const res = await deleteDecisionInstance(
        request,
        decisionEvaluationKey,
        userWithDeleteInstancePermissionToken,
      );

      // then
      // DELETE_DECISION_INSTANCE on the decision is enough; no read permission
      // is needed to delete its instances.
      await assertStatusCode(res, 204);
    }).toPass(defaultAssertionOptions);
  });
});
