/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Navigate, useLocation} from 'react-router';
import {Paths} from 'modules/Routes';
import {useProcessInstance} from 'modules/queries/processInstance/useProcessInstance';
import {useProcessInstancePageParams} from './ProcessInstance/useProcessInstancePageParams';

const DefaultTabRedirect: React.FC = () => {
  const location = useLocation();
  const {processInstanceId} = useProcessInstancePageParams();
  const {data: processInstance} = useProcessInstance();
  const pathname =
    processInstance?.hasIncident === true
      ? Paths.processInstanceIncidents({processInstanceId})
      : Paths.processInstanceVariables({processInstanceId});
  return <Navigate to={{pathname, search: location.search}} replace />;
};

export {DefaultTabRedirect};
