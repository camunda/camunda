/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test} from '@playwright/test';
import {cancelProcessInstance} from '../../../../utils/zeebeClient';
import {
  assertInvalidState,
  assertNotFoundRequest,
  assertStatusCode,
} from '../../../../utils/http';
import {validateResponse} from '../../../../json-body-assertions';
import {
  broadcastSignal,
  correlateMessage,
  createInstanceOnceDeployed,
  deployCallActivityPair,
  deployConditionalStartProcess,
  deployMessageStartProcess,
  deploySignalStartProcess,
  deployUserTaskProcessVersions,
  evaluateConditionals,
  expectProcessInstanceCount,
  findUserTask,
  migrateProcessInstance,
  publishMessage,
  resolveIncident,
  resumeDefinitionOnEveryPartition,
  resumeEventStartedDefinitionOnEveryPartition,
  searchIncidentByPIK,
  searchProcessInstances,
  suspendDefinitionOnEveryPartition,
  suspendEventStartedDefinitionOnEveryPartition,
  uniqueConditionVariable,
} from '@requestHelpers';
import {
  defaultAssertionOptions,
  uniquePrefixedId,
} from '../../../../utils/constants';

const USER_TASK_ELEMENT_ID = 'Activity_1xqonra';

test.describe('Process Definition Suspension API — start events, call activities and migration', () => {
  let instancesToCancel: string[] = [];

  test.beforeEach(() => {
    instancesToCancel = [];
  });

  test.afterEach(async () => {
    for (const processInstanceKey of instancesToCancel.filter(Boolean)) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test('Publishing the start message starts nothing while the only version is suspended and starts an instance after resume', async ({
    request,
  }) => {
    const processDefinitionId = uniquePrefixedId('suspended-msgstart');
    const messageName = uniquePrefixedId('suspended-msg');
    const controlProcessDefinitionId = uniquePrefixedId(
      'suspended-msgstart-control',
    );
    const controlMessageName = uniquePrefixedId('suspended-msg-control');
    await deployMessageStartProcess(
      controlProcessDefinitionId,
      controlMessageName,
    );
    const version = await deployMessageStartProcess(
      processDefinitionId,
      messageName,
    );
    await suspendEventStartedDefinitionOnEveryPartition(request, version);

    // One correlation key routes both publishes to the same partition, so once
    // the control instance is searchable an instance of the suspended
    // definition would be too.
    const correlationKey = uniquePrefixedId('QA-KEY');
    await publishMessage(request, messageName, correlationKey);
    await publishMessage(request, controlMessageName, correlationKey);
    await expectProcessInstanceCount(
      request,
      {processDefinitionId: controlProcessDefinitionId},
      1,
    );
    const [control] = await searchProcessInstances(request, {
      processDefinitionId: controlProcessDefinitionId,
    });
    instancesToCancel.push(control!.processInstanceKey);
    expect(
      await searchProcessInstances(request, {processDefinitionId}),
    ).toHaveLength(0);

    await resumeEventStartedDefinitionOnEveryPartition(request, version);
    await publishMessage(request, messageName, uniquePrefixedId('QA-KEY'));

    await expectProcessInstanceCount(request, {processDefinitionId}, 1);
    const [started] = await searchProcessInstances(request, {
      processDefinitionId,
    });
    instancesToCancel.push(started!.processInstanceKey);
    expect(started!.processDefinitionKey).toBe(version.processDefinitionKey);
  });

  test('Correlating the start message is rejected with 404 while the only version is suspended and starts an instance after resume', async ({
    request,
  }) => {
    const processDefinitionId = uniquePrefixedId('suspended-correlate');
    const messageName = uniquePrefixedId('suspended-correlate-msg');
    const version = await deployMessageStartProcess(
      processDefinitionId,
      messageName,
    );
    await suspendEventStartedDefinitionOnEveryPartition(request, version);

    const rejectedKey = uniquePrefixedId('QA-KEY');
    await assertNotFoundRequest(
      await correlateMessage(request, messageName, rejectedKey),
      `Expected to find subscription for message with name '${messageName}' and correlation key '${rejectedKey}', but none was found.`,
    );

    await resumeEventStartedDefinitionOnEveryPartition(request, version);
    const res = await correlateMessage(
      request,
      messageName,
      uniquePrefixedId('QA-KEY'),
    );
    await assertStatusCode(res, 200);
    await validateResponse(
      {path: '/messages/correlation', method: 'POST', status: '200'},
      res,
    );
    const {processInstanceKey} = await res.json();
    instancesToCancel.push(processInstanceKey);

    await expectProcessInstanceCount(request, {processDefinitionId}, 1);
    const [started] = await searchProcessInstances(request, {
      processDefinitionId,
    });
    expect(started).toMatchObject({
      processInstanceKey,
      processDefinitionKey: version.processDefinitionKey,
    });
  });

  test('Publish and correlate start the latest active version while the latest is suspended, and the latest again after resume', async ({
    request,
  }) => {
    const processDefinitionId = uniquePrefixedId('suspended-msgstart-latest');
    const messageName = uniquePrefixedId('suspended-msg-latest');
    const v1 = await deployMessageStartProcess(
      processDefinitionId,
      messageName,
    );
    const v2 = await deployMessageStartProcess(
      processDefinitionId,
      messageName,
      '-v2',
    );
    expect(v2.processDefinitionVersion).toBe(v1.processDefinitionVersion + 1);
    await suspendEventStartedDefinitionOnEveryPartition(request, v2);

    await publishMessage(request, messageName, uniquePrefixedId('QA-KEY'));
    const correlated = await correlateMessage(
      request,
      messageName,
      uniquePrefixedId('QA-KEY'),
    );
    await assertStatusCode(correlated, 200);

    await expectProcessInstanceCount(
      request,
      {processDefinitionKey: v1.processDefinitionKey},
      2,
    );
    const whileSuspended = await searchProcessInstances(request, {
      processDefinitionId,
    });
    instancesToCancel.push(
      ...whileSuspended.map((instance) => instance.processInstanceKey),
    );
    expect(whileSuspended).toHaveLength(2);
    expect(
      whileSuspended.map((instance) => instance.processInstanceKey),
    ).toContain((await correlated.json()).processInstanceKey);

    await resumeEventStartedDefinitionOnEveryPartition(request, v2);
    await publishMessage(request, messageName, uniquePrefixedId('QA-KEY'));

    await expectProcessInstanceCount(
      request,
      {processDefinitionKey: v2.processDefinitionKey},
      1,
    );
    const [afterResume] = await searchProcessInstances(request, {
      processDefinitionKey: v2.processDefinitionKey,
    });
    instancesToCancel.push(afterResume!.processInstanceKey);
    expect(
      await searchProcessInstances(request, {processDefinitionId}),
    ).toHaveLength(3);
  });

  test('A signal broadcast skips the suspended subscriber, starts the other and is not replayed on resume', async ({
    request,
  }) => {
    const signalName = uniquePrefixedId('suspended-signal');
    const activeId = uniquePrefixedId('suspended-sigstart-active');
    const suspendedId = uniquePrefixedId('suspended-sigstart-suspended');
    await deploySignalStartProcess(activeId, signalName);
    const suspended = await deploySignalStartProcess(suspendedId, signalName);
    await suspendEventStartedDefinitionOnEveryPartition(request, suspended);

    await broadcastSignal(request, signalName);

    await expectProcessInstanceCount(
      request,
      {processDefinitionId: activeId},
      1,
    );
    expect(
      await searchProcessInstances(request, {processDefinitionId: suspendedId}),
    ).toHaveLength(0);

    await resumeEventStartedDefinitionOnEveryPartition(request, suspended);
    await broadcastSignal(request, signalName);

    await expect(async () => {
      expect(
        await searchProcessInstances(request, {processDefinitionId: activeId}),
      ).toHaveLength(2);
      expect(
        await searchProcessInstances(request, {
          processDefinitionId: suspendedId,
        }),
      ).toHaveLength(1);
    }).toPass(defaultAssertionOptions);
  });

  test('A conditional evaluation skips the suspended definition, starts the other and starts both after resume', async ({
    request,
  }) => {
    const conditionVariable = uniqueConditionVariable();
    const active = await deployConditionalStartProcess(
      uniquePrefixedId('suspended-condstart-active'),
      conditionVariable,
    );
    const suspended = await deployConditionalStartProcess(
      uniquePrefixedId('suspended-condstart-suspended'),
      conditionVariable,
    );
    await suspendEventStartedDefinitionOnEveryPartition(request, suspended);

    const whileSuspended = await evaluateConditionals(request, {
      variables: {[conditionVariable]: true},
    });
    instancesToCancel.push(
      ...whileSuspended.processInstances.map(
        (instance) => instance.processInstanceKey,
      ),
    );
    expect(
      whileSuspended.processInstances.map(
        (instance) => instance.processDefinitionKey,
      ),
    ).toEqual([active.processDefinitionKey]);

    await resumeEventStartedDefinitionOnEveryPartition(request, suspended);
    const afterResume = await evaluateConditionals(request, {
      variables: {[conditionVariable]: true},
    });
    instancesToCancel.push(
      ...afterResume.processInstances.map(
        (instance) => instance.processInstanceKey,
      ),
    );
    expect(
      afterResume.processInstances
        .map((instance) => instance.processDefinitionKey)
        .sort(),
    ).toEqual(
      [active.processDefinitionKey, suspended.processDefinitionKey].sort(),
    );
  });

  test('A conditional evaluation naming the suspended version by key succeeds and starts nothing', async ({
    request,
  }) => {
    const conditionVariable = uniqueConditionVariable();
    const version = await deployConditionalStartProcess(
      uniquePrefixedId('suspended-condstart-by-key'),
      conditionVariable,
    );
    await suspendEventStartedDefinitionOnEveryPartition(request, version);

    const whileSuspended = await evaluateConditionals(request, {
      processDefinitionKey: version.processDefinitionKey,
      variables: {[conditionVariable]: true},
    });
    expect(whileSuspended.processInstances).toEqual([]);

    await resumeEventStartedDefinitionOnEveryPartition(request, version);
    const afterResume = await evaluateConditionals(request, {
      processDefinitionKey: version.processDefinitionKey,
      variables: {[conditionVariable]: true},
    });
    instancesToCancel.push(
      ...afterResume.processInstances.map(
        (instance) => instance.processInstanceKey,
      ),
    );
    expect(afterResume.processInstances).toEqual([
      expect.objectContaining({
        processDefinitionKey: version.processDefinitionKey,
      }),
    ]);
  });

  test('A call activity raises an incident while its only child version is suspended and creates the child after resume and resolve', async ({
    request,
  }) => {
    const {parentId, childId, child} = await deployCallActivityPair(
      uniquePrefixedId('suspended-call'),
    );
    await suspendDefinitionOnEveryPartition(request, child, (key) =>
      instancesToCancel.push(key),
    );

    const parent = await createInstanceOnceDeployed(parentId, 1);
    instancesToCancel.push(parent.processInstanceKey);

    const [incident] = await searchIncidentByPIK(request, {
      processInstanceKey: parent.processInstanceKey,
    });
    expect(incident).toMatchObject({
      errorType: 'CALLED_ELEMENT_ERROR',
      errorMessage: `Expected to create instance of process with ID '${childId}' and version ${child.processDefinitionVersion} (key ${child.processDefinitionKey}), but it is suspended`,
    });
    expect(
      await searchProcessInstances(request, {
        parentProcessInstanceKey: parent.processInstanceKey,
      }),
    ).toHaveLength(0);

    await resumeDefinitionOnEveryPartition(request, child, (key) =>
      instancesToCancel.push(key),
    );
    await resolveIncident(request, incident!.incidentKey);

    await expectProcessInstanceCount(
      request,
      {
        parentProcessInstanceKey: parent.processInstanceKey,
        processDefinitionKey: child.processDefinitionKey,
      },
      1,
    );
  });

  test('Migrating an instance onto a suspended version is rejected and succeeds after resume', async ({
    request,
  }) => {
    const processDefinitionId = uniquePrefixedId('suspended-migration-target');
    const [v1, v2] = await deployUserTaskProcessVersions(
      processDefinitionId,
      2,
    );
    const instance = await createInstanceOnceDeployed(processDefinitionId, 1);
    instancesToCancel.push(instance.processInstanceKey);
    await findUserTask(request, instance.processInstanceKey, 'CREATED');
    await suspendDefinitionOnEveryPartition(request, v2!, (key) =>
      instancesToCancel.push(key),
    );

    const rejected = await migrateProcessInstance(
      request,
      instance.processInstanceKey,
      v2!.processDefinitionKey,
      [USER_TASK_ELEMENT_ID],
    );
    await assertInvalidState(rejected);
    expect((await rejected.json()).detail).toContain(
      `Expected to migrate process instance to process definition with key '${v2!.processDefinitionKey}' but it is suspended`,
    );
    const [notMigrated] = await searchProcessInstances(request, {
      processInstanceKey: instance.processInstanceKey,
    });
    expect(notMigrated).toMatchObject({
      processDefinitionKey: v1!.processDefinitionKey,
      state: 'ACTIVE',
    });

    await resumeDefinitionOnEveryPartition(request, v2!, (key) =>
      instancesToCancel.push(key),
    );
    await assertStatusCode(
      await migrateProcessInstance(
        request,
        instance.processInstanceKey,
        v2!.processDefinitionKey,
        [USER_TASK_ELEMENT_ID],
      ),
      204,
    );

    await expect(async () => {
      const [migrated] = await searchProcessInstances(request, {
        processInstanceKey: instance.processInstanceKey,
      });
      expect(migrated?.processDefinitionKey).toBe(v2!.processDefinitionKey);
    }).toPass(defaultAssertionOptions);
  });
});
