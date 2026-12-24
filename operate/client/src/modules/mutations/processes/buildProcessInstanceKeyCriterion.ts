/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {QueryProcessInstancesRequestBody} from '@camunda/camunda-api-zod-schemas/8.9';

type ProcessInstanceKeyFilter = NonNullable<
  QueryProcessInstancesRequestBody['filter']
>['processInstanceKey'];
type IdCriterion = Exclude<ProcessInstanceKeyFilter, string | undefined>;

const buildProcessInstanceKeyCriterion = (
  includeIds: string[] = [],
  excludeIds: string[] = [],
  baseFilter?: ProcessInstanceKeyFilter,
): IdCriterion | undefined => {
  const criterion: IdCriterion =
    typeof baseFilter === 'string' ? {$eq: baseFilter} : {...baseFilter};
  if (includeIds.length > 0) {
    // Don't intersect with the base $in: it holds raw user input, which can spell
    // the same key differently (leading zeros) and would drop selected rows.
    criterion.$in = includeIds;
  }
  if (excludeIds.length > 0) {
    criterion.$notIn = excludeIds;
  }
  return Object.keys(criterion).length > 0 ? criterion : undefined;
};

export {buildProcessInstanceKeyCriterion};
