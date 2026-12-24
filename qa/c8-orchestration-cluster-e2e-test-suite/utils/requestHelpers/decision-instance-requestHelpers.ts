/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {APIRequestContext, expect} from '@playwright/test';
import {
  createSingleInstance,
  deploy,
  deployWithSubstitutions,
} from '../zeebeClient';
import {validateResponse} from '../../json-body-assertions';
import {
  assertStatusCode,
  buildUrl,
  jsonHeaders,
  assertRequiredFields,
} from 'utils/http';
import {defaultAssertionOptions} from '../constants';
import {decisionInstanceRequiredFields} from 'utils/beans/requestBeans';
import {waitForAssertion} from 'utils/waitForAssertion';

export interface DecisionInstance {
  decisionEvaluationInstanceKey: string;
  state: 'EVALUATED' | 'FAILED' | 'UNSPECIFIED' | 'UNKNOWN';
  evaluationDate: string;
  decisionDefinitionId: string;
  decisionDefinitionName: string;
  decisionDefinitionVersion: number;
  decisionDefinitionType:
    'DECISION_TABLE' | 'LITERAL_EXPRESSION' | 'UNSPECIFIED' | 'UNKNOWN';
  result: string;
  tenantId: string;
  decisionEvaluationKey: string;
  processDefinitionKey: string;
  processInstanceKey: string;
  decisionDefinitionKey: string;
  elementInstanceKey: string;
  rootDecisionDefinitionKey: string;
}

export async function searchDecisionInstancesByProcessInstanceKey(
  processInstanceKey: string,
  request: APIRequestContext,
) {
  const foundDecisionInstances: DecisionInstance[] = [];

  await waitForAssertion({
    assertion: async () => {
      foundDecisionInstances.length = 0;
      await expect(async () => {
        const res = await request.post(buildUrl('/decision-instances/search'), {
          headers: jsonHeaders(),
          data: {
            page: {
              from: 0,
              limit: 10,
            },
            filter: {
              processInstanceKey: processInstanceKey,
            },
          },
        });

        await assertStatusCode(res, 200);
        await validateResponse(
          {
            path: '/decision-instances/search',
            method: 'POST',
            status: '200',
          },
          res,
        );

        const body = await res.json();
        body.items.forEach((item: Record<string, unknown>) => {
          expect(item.state).toEqual('EVALUATED');
        });
        expect(body.items.length).toBeGreaterThan(0);
        for (const element of body.items) {
          assertRequiredFields(element, decisionInstanceRequiredFields);
          foundDecisionInstances.push(element as DecisionInstance);
        }
      }).toPass(defaultAssertionOptions);
    },
    onFailure: async () => {},
    maxRetries: 10,
  });
  return foundDecisionInstances;
}

export async function createMammalProcessInstanceAndDeployMammalDecision(
  request: APIRequestContext,
) {
  await deploy([
    './resources/mammalAnimalProcess.bpmn',
    './resources/isMammal_.dmn',
  ]);
  const instance = await createSingleInstance('mammalAnimalProcess', 1, {
    hasHairOrFur: true,
    warmBlooded: true,
    givesMilk: true,
  });
  const decisions: DecisionInstance[] =
    await searchDecisionInstancesByProcessInstanceKey(
      instance.processInstanceKey,
      request,
    );
  return {
    decisions,
    instance,
  };
}

const SIMPLE_DECISION_EVALUATION_VARIABLES = {
  userStatus: 'Regular',
  CalculateEngagementScore: 40,
};

/**
 * Deploys simpleDecisionTable1.dmn under a unique decision id, evaluates it once
 * and returns the key of the resulting decision instance.
 */
export async function deployAndEvaluateUniqueDecision(
  request: APIRequestContext,
  decisionId: string,
): Promise<string> {
  const deployment = await deployWithSubstitutions(
    './resources/simpleDecisionTable1.dmn',
    {
      Definitions_1lja2g1: `drd-${decisionId}`,
      Decision_f6ej9i5: decisionId,
      SingleTableDecision: decisionId,
    },
  );
  expect(deployment.decisions).toHaveLength(1);

  const res = await request.post(buildUrl('/decision-definitions/evaluation'), {
    headers: jsonHeaders(),
    data: {
      decisionDefinitionId: decisionId,
      variables: SIMPLE_DECISION_EVALUATION_VARIABLES,
    },
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/decision-definitions/evaluation', method: 'POST', status: '200'},
    res,
  );
  const body = await res.json();
  expect(body.evaluatedDecisions).toHaveLength(1);
  return body.evaluatedDecisions[0].decisionEvaluationInstanceKey;
}

export async function searchDecisionInstancesByDecisionDefinitionId(
  request: APIRequestContext,
  decisionDefinitionId: string,
  token?: string,
) {
  const res = await request.post(buildUrl('/decision-instances/search'), {
    headers: jsonHeaders(token),
    data: {filter: {decisionDefinitionId}},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/decision-instances/search', method: 'POST', status: '200'},
    res,
  );
  return res.json();
}

export async function getDecisionInstance(
  request: APIRequestContext,
  decisionEvaluationInstanceKey: string,
  token?: string,
) {
  return request.get(
    buildUrl('/decision-instances/{decisionEvaluationInstanceKey}', {
      decisionEvaluationInstanceKey,
    }),
    {headers: jsonHeaders(token)},
  );
}

export async function deleteDecisionInstance(
  request: APIRequestContext,
  decisionEvaluationKey: string,
  token?: string,
) {
  return request.post(
    buildUrl('/decision-instances/{decisionEvaluationKey}/deletion', {
      decisionEvaluationKey,
    }),
    {headers: jsonHeaders(token)},
  );
}

export async function deleteDecisionInstancesBatch(
  request: APIRequestContext,
  filter: Record<string, unknown>,
  token?: string,
) {
  return request.post(buildUrl('/decision-instances/deletion'), {
    headers: jsonHeaders(token),
    data: {filter},
  });
}

/**
 * Returns the decision evaluation key of the only instance of the given
 * decision, as the single-delete endpoint expects it.
 */
export async function getDecisionEvaluationKey(
  request: APIRequestContext,
  decisionDefinitionId: string,
): Promise<string> {
  const body = await searchDecisionInstancesByDecisionDefinitionId(
    request,
    decisionDefinitionId,
  );
  expect(body.page.totalItems).toBe(1);
  return body.items[0].decisionEvaluationKey;
}
