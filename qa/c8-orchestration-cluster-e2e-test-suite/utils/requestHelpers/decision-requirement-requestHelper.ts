/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {APIRequestContext, expect} from '@playwright/test';
import {deploy, deployWithSubstitutions} from '../zeebeClient';
import {assertStatusCode, buildUrl, jsonHeaders, textXMLHeaders} from '../http';
import {validateResponse} from '../../json-body-assertions';
import {DecisionRequirementsDeployment} from '@camunda8/sdk/dist/c8/lib/C8Dto';

export async function deployMammalDecisionAndStoreResponse(
  decisionRequirements: DecisionRequirementsDeployment[],
) {
  const response = await deploy(['./resources/isMammal_.dmn']);
  expect(response.decisionRequirements.length).toBe(1);
  decisionRequirements.push(
    response.decisionRequirements[0] as DecisionRequirementsDeployment,
  );
}

export async function deployTwoSimpleDecisionsAndStoreResponse(
  decisionRequirements: DecisionRequirementsDeployment[],
) {
  const response = await deploy([
    './resources/simpleDecisionTable1.dmn',
    './resources/simpleDecisionTable2.dmn',
  ]);
  expect(response.decisionRequirements.length).toBe(2);
  for (const decisionRequirementElement of response.decisionRequirements) {
    decisionRequirements.push(
      decisionRequirementElement as DecisionRequirementsDeployment,
    );
  }
}

/**
 * Deploys simpleDecisionTable1.dmn under a unique decision requirements id and
 * decision id, and returns the decision requirements key.
 */
export async function deployUniqueDecisionRequirements(
  decisionRequirementsId: string,
  decisionId: string,
): Promise<string> {
  const response = await deployWithSubstitutions(
    './resources/simpleDecisionTable1.dmn',
    {
      Definitions_1lja2g1: decisionRequirementsId,
      Decision_f6ej9i5: decisionId,
      SingleTableDecision: decisionId,
    },
  );
  expect(response.decisionRequirements).toHaveLength(1);
  return response.decisionRequirements[0].decisionRequirementsKey;
}

export async function searchDecisionRequirementsById(
  request: APIRequestContext,
  decisionRequirementsId: string,
  token?: string,
) {
  const res = await request.post(buildUrl('/decision-requirements/search'), {
    headers: jsonHeaders(token),
    data: {filter: {decisionRequirementsId}},
  });
  await assertStatusCode(res, 200);
  await validateResponse(
    {path: '/decision-requirements/search', method: 'POST', status: '200'},
    res,
  );
  return res.json();
}

export async function getDecisionRequirements(
  request: APIRequestContext,
  decisionRequirementsKey: string,
  token?: string,
) {
  return request.get(
    buildUrl('/decision-requirements/{decisionRequirementsKey}', {
      decisionRequirementsKey,
    }),
    {headers: jsonHeaders(token)},
  );
}

export async function getDecisionRequirementsXml(
  request: APIRequestContext,
  decisionRequirementsKey: string,
  token?: string,
) {
  return request.get(
    buildUrl('/decision-requirements/{decisionRequirementsKey}/xml', {
      decisionRequirementsKey,
    }),
    {headers: textXMLHeaders(token)},
  );
}
