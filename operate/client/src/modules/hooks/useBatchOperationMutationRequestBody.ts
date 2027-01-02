/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useSearchParams} from 'react-router';
import {variableFilterStore} from 'modules/stores/variableFilter';
import {processInstancesSelectionStore} from 'modules/stores/processInstancesSelection';
import {buildMutationRequestBody} from 'modules/utils/buildMutationRequestBody';

const getIncludeIds = (selectedIds: string[], visibleIds: string[], visibleRunningIds: string[]) => {
  if (selectedIds.length === 0) {
    return [];
  }
  const visibleIdSet = new Set(visibleIds);
  const visibleRunningIdSet = new Set(visibleRunningIds);
  const eligibleIds = selectedIds.filter((id) => !visibleIdSet.has(id) || visibleRunningIdSet.has(id));
  
  // The selected instances can finish before the user confirms the operation.
  // Without any key, the request would match every instance on the page's filter.
  return eligibleIds.length > 0 ? eligibleIds : selectedIds;
};

const useBatchOperationMutationRequestBody = () => {
  const variable = variableFilterStore.variable;
  const [searchParams] = useSearchParams();

  const {
    selectedProcessInstanceIds,
    excludedProcessInstanceIds,
    runtime: {visibleIds, visibleRunningIds},
  } = processInstancesSelectionStore;

  const includeIds = getIncludeIds(
    selectedProcessInstanceIds,
    visibleIds,
    visibleRunningIds,
  );

  return buildMutationRequestBody({
    searchParams,
    includeIds,
    excludeIds: excludedProcessInstanceIds,
    variableFilter: variable,
  });
};

export {getIncludeIds, useBatchOperationMutationRequestBody};
