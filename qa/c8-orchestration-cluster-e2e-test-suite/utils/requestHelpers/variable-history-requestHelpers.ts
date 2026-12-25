/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {APIRequestContext} from 'playwright-core';
import {expect} from '@playwright/test';
import {assertStatusCode, buildUrl, jsonHeaders} from '../http';
import {defaultAssertionOptions} from '../constants';
import {startInstanceWithRetry} from './process-instance-requestHelpers';

export async function createProcessInstanceWithVariables(
  request: APIRequestContext,
  processDefinitionId: string,
  variables: Record<string, unknown>,
): Promise<string> {
  const res = await startInstanceWithRetry(
    request,
    processDefinitionId,
    variables,
  );
  await assertStatusCode(res, 200);
  return String((await res.json()).processInstanceKey);
}

export async function setVariablesViaApi(
  request: APIRequestContext,
  elementInstanceKey: string,
  variables: Record<string, unknown>,
  local = false,
): Promise<void> {
  const res = await request.put(
    buildUrl('/element-instances/{elementInstanceKey}/variables', {
      elementInstanceKey,
    }),
    {headers: jsonHeaders(), data: {variables, local}},
  );
  await assertStatusCode(res, 204);
}

export async function expectVariableHistoryCount(
  request: APIRequestContext,
  filter: {processInstanceKey: string; name?: string; scopeKey?: string},
  count: number,
): Promise<void> {
  await expect(async () => {
    const res = await request.post(buildUrl('/variables/history/search'), {
      headers: jsonHeaders(),
      data: {filter},
    });
    await assertStatusCode(res, 200);
    expect((await res.json()).page.totalItems).toBe(count);
  }).toPass(defaultAssertionOptions);
}

// Operate lists variables from the variable index, which can lag behind the
// history index; open a variable's history only once it is listed there.
export async function expectVariableListed(
  request: APIRequestContext,
  filter: {processInstanceKey: string; name: string; scopeKey?: string},
): Promise<void> {
  await expect(async () => {
    const res = await request.post(buildUrl('/variables/search'), {
      headers: jsonHeaders(),
      data: {filter},
    });
    await assertStatusCode(res, 200);
    expect((await res.json()).page.totalItems).toBe(1);
  }).toPass(defaultAssertionOptions);
}
