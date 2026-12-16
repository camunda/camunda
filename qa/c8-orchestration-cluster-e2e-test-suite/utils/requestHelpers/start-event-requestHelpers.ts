/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {randomUUID} from 'crypto';
import type {APIRequestContext, APIResponse} from '@playwright/test';
import {assertStatusCode, buildUrl, jsonHeaders} from '../http';
import {generateUniqueId} from '../constants';
import {validateResponse} from 'json-body-assertions';
import {deployWithSubstitutions} from '../zeebeClient';

/**
 * Deploys the message-start model, which parks on a user task, under a per-test
 * process id and message name. Redeploying the same id needs a `nameSuffix`, or
 * Zeebe deduplicates the deployment and returns the existing version.
 */
export async function deployMessageStartProcess(
  processDefinitionId: string,
  messageName: string,
  nameSuffix = '',
) {
  const deployment = await deployWithSubstitutions(
    './resources/message_start_business_id_process.bpmn',
    {
      message_start_business_id_process: processDefinitionId,
      start_business_id_msg: messageName,
      ...(nameSuffix
        ? {
            'name="Message Start Business ID Process"': `name="Message Start Business ID Process${nameSuffix}"`,
          }
        : {}),
    },
  );
  return deployment.processes[0];
}

/** The model ends right after its signal start event. */
export async function deploySignalStartProcess(
  processDefinitionId: string,
  signalName: string,
) {
  const deployment = await deployWithSubstitutions(
    './resources/signal_start_permission_process.bpmn',
    {
      signal_start_permission_process: processDefinitionId,
      SignalStartPermissionSignal: signalName,
    },
  );
  return deployment.processes[0];
}

/** A variable name no other test's condition reads, valid as a FEEL name. */
export function uniqueConditionVariable(): string {
  return `qaGo${generateUniqueId()}`;
}

/**
 * Deploys the conditional-start model with the start condition
 * `=<conditionVariable> = true`. Its service task gets a per-test job type, so
 * the instances wait there and no other test's worker completes them.
 */
export async function deployConditionalStartProcess(
  processDefinitionId: string,
  conditionVariable: string,
) {
  const deployment = await deployWithSubstitutions(
    './resources/conditional_start_event_single.bpmn',
    {
      Process_0z64umr: processDefinitionId,
      '=x &gt; 10': `=${conditionVariable} = true`,
      'type="waitTask"': `type="${processDefinitionId}-job"`,
    },
  );
  return deployment.processes[0];
}

/** A fresh `messageId` keeps deduplication from swallowing a repeated publish. */
export async function publishMessage(
  request: APIRequestContext,
  name: string,
  correlationKey: string,
): Promise<void> {
  const res = await request.post(buildUrl('/messages/publication'), {
    headers: jsonHeaders(),
    data: {name, correlationKey, timeToLive: 0, messageId: randomUUID()},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/messages/publication', method: 'POST', status: '200'},
    res,
  );
}

export function correlateMessage(
  request: APIRequestContext,
  name: string,
  correlationKey: string,
): Promise<APIResponse> {
  return request.post(buildUrl('/messages/correlation'), {
    headers: jsonHeaders(),
    data: {name, correlationKey},
  });
}

export async function broadcastSignal(
  request: APIRequestContext,
  signalName: string,
): Promise<void> {
  const res = await request.post(buildUrl('/signals/broadcast'), {
    headers: jsonHeaders(),
    data: {signalName},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/signals/broadcast', method: 'POST', status: '200'},
    res,
  );
}

export type ConditionalEvaluation = {
  conditionalEvaluationKey: string;
  tenantId: string;
  processInstances: Array<{
    processDefinitionKey: string;
    processInstanceKey: string;
  }>;
};

export async function evaluateConditionals(
  request: APIRequestContext,
  data: {variables: Record<string, unknown>; processDefinitionKey?: string},
): Promise<ConditionalEvaluation> {
  const res = await request.post(buildUrl('/conditionals/evaluation'), {
    headers: jsonHeaders(),
    data,
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/conditionals/evaluation', method: 'POST', status: '200'},
    res,
  );
  return res.json();
}
