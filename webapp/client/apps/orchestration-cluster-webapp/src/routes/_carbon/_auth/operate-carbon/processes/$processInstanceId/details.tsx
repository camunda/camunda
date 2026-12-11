/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute} from '@tanstack/react-router';
import {ProcessInstanceDetails} from '#/operate/pages/ProcessInstance/ProcessInstanceDetails';

const Route = createFileRoute('/_carbon/_auth/operate-carbon/processes/$processInstanceId/details')({
	component: ProcessInstanceDetails,
});

export {Route};
