/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Navigate, useLocation} from 'react-router-dom';
import {Paths} from 'modules/Routes';
import {getClientConfig} from 'modules/utils/getClientConfig';
import {useProcessInstance} from 'modules/queries/processInstance/useProcessInstance';
import {useProcessInstanceElementSelection} from 'modules/hooks/useProcessInstanceElementSelection';
import {useWaitStateStatistics} from 'modules/queries/waitStateStatistics/useWaitStateStatistics';
import {hasProcessLevelWaitState} from 'modules/utils/waitStates';
import {useProcessInstancePageParams} from './ProcessInstance/useProcessInstancePageParams';

const DefaultTabRedirect: React.FC = () => {
  const location = useLocation();
  const {processInstanceId} = useProcessInstancePageParams();
  const {data: processInstance, isLoading: isProcessInstanceLoading} =
    useProcessInstance();
  const {hasSelection} = useProcessInstanceElementSelection();
  const {data: waitStateStatistics, isLoading: isWaitStateLoading} =
    useWaitStateStatistics({
      enabled: getClientConfig().waitStatesEnabled,
    });

  if (isProcessInstanceLoading || isWaitStateLoading) {
    return null;
  }

  const isProcessLevelWaiting = hasProcessLevelWaitState(
    waitStateStatistics,
    processInstance?.processDefinitionId,
  );
  const pathname =
    processInstance?.hasIncident === true
      ? Paths.processInstanceIncidents({processInstanceId})
      : hasSelection || isProcessLevelWaiting
        ? Paths.processInstanceDetails({processInstanceId})
        : Paths.processInstanceVariables({processInstanceId});
  return <Navigate to={{pathname, search: location.search}} replace />;
};

export {DefaultTabRedirect};
