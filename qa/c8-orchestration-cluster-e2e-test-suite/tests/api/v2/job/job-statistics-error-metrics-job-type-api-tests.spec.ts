/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {randomUUID} from 'crypto';
import {
  assertInvalidArgument,
  assertStatusCode,
  buildUrl,
  encode,
  jsonHeaders,
} from '../../../../utils/http';
import {validateResponse} from '../../../../json-body-assertions';
import {
  activateJobToObtainAValidJobKey,
  createUser,
  failJob,
  grantUserResourceAuthorization,
  getLast24HoursRange,
} from '@requestHelpers';
import {extendedAssertionOptions} from 'utils/constants';
import {cleanupUsers} from 'utils/usersCleanup';
import {
  cancelProcessInstance,
  createSingleInstance,
  deployWithSubstitutions,
} from '../../../../utils/zeebeClient';

test.describe.parallel('Get error metrics for a job type API Tests', () => {
  let userWithResourcesAuthorizationToSendRequest: {
    username: string;
    name: string;
    email: string;
    password: string;
  } = {} as {
    username: string;
    name: string;
    email: string;
    password: string;
  };
  const {fromDate, toDate} = getLast24HoursRange();

  test.beforeAll(async ({request}) => {
    await test.step('Setup - Create test user with Resource Authorization and user for granting Authorization', async () => {
      userWithResourcesAuthorizationToSendRequest = await createUser(request);
      await grantUserResourceAuthorization(
        request,
        userWithResourcesAuthorizationToSendRequest,
      );
    });
  });

  test.afterAll(async ({request}) => {
    await test.step('Cleanup - Delete test users', async () => {
      await cleanupUsers(request, [
        userWithResourcesAuthorizationToSendRequest.username,
      ]);
    });
  });

  test('Get error metrics for a job type - success', async ({request}) => {
    const runSuffix = randomUUID().slice(0, 8);
    const processId = `jobApiProcess-errorMetrics-${runSuffix}`;
    const jobType = `jobApiTaskType-errorMetrics-${runSuffix}`;
    let processInstanceKey: string | undefined;

    try {
      await test.step('Setup - Create a failed job with an empty errorMessage', async () => {
        await deployWithSubstitutions('./resources/job_api_process.bpmn', {
          jobApiProcess: processId,
          jobApiTaskType: jobType,
        });
        const instance = await createSingleInstance(processId, 1);
        processInstanceKey = instance.processInstanceKey;
        const jobKey = await activateJobToObtainAValidJobKey(request, jobType);
        await failJob(request, String(jobKey), 0, '');
      });

      await test.step('Get error metrics for a job type without error code and without errorMessage', async () => {
        await expect(async () => {
          const res = await request.post(buildUrl('/jobs/statistics/errors'), {
            headers: jsonHeaders(),
            data: {filter: {from: fromDate, to: toDate, jobType}},
          });
          await assertStatusCode(res, 200);
          await validateResponse(
            {
              path: '/jobs/statistics/errors',
              method: 'POST',
              status: '200',
            },
            res,
          );
          const {items} = await res.json();
          expect(items.length).toBeGreaterThan(0);
          expect(items[0].errorMessage).toBe('');
        }).toPass(extendedAssertionOptions);
      });
    } finally {
      if (processInstanceKey) {
        await cancelProcessInstance(processInstanceKey);
      }
    }
  });

  test('Get error metrics for a job type without jobType - Bad Request', async ({
    request,
  }) => {
    const res = await request.post(buildUrl('/jobs/statistics/errors'), {
      headers: jsonHeaders(),
      data: {
        filter: {
          from: fromDate,
          to: toDate,
        },
      },
    });
    await assertInvalidArgument(res, 400, 'No jobType provided.');
  });

  test('Get error metrics for a job type - Forbidden, empty result', async ({
    request,
  }) => {
    const token = encode(
      `${userWithResourcesAuthorizationToSendRequest.username}:${userWithResourcesAuthorizationToSendRequest.password}`,
    );
    const res = await request.post(buildUrl('/jobs/statistics/errors'), {
      headers: jsonHeaders(token), // overrides default demo:demo
      data: {
        filter: {
          from: fromDate,
          to: toDate,
          jobType: 'meowJobType',
        },
      },
    });

    await assertStatusCode(res, 200);
    await validateResponse(
      {
        path: '/jobs/statistics/errors',
        method: 'POST',
        status: '200',
      },
      res,
    );
    const responseBody = await res.json();
    expect(responseBody.items).toHaveLength(0);
  });
});
