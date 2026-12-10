/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute} from '@tanstack/react-router';
import {ProcessInstanceOperationsLog} from '#/operate/pages/ProcessInstance/ProcessInstanceOperationsLog';
import {processInstanceOperationsLogSearchSchema} from '#/operate/pages/ProcessInstance/processInstanceOperationsLog.schema';

const Route = createFileRoute('/_carbon/_auth/operate-carbon/processes/$processInstanceId/operations-log')({
	validateSearch: processInstanceOperationsLogSearchSchema,
	component: function ProcessInstanceOperationsLogRoute() {
		return <ProcessInstanceOperationsLog search={Route.useSearch()} />;
	},
});

export {Route};
