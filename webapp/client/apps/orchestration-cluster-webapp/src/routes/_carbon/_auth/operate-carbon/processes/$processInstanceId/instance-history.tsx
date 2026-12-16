/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute, redirect} from '@tanstack/react-router';

const Route = createFileRoute('/_carbon/_auth/operate-carbon/processes/$processInstanceId/instance-history')({
	beforeLoad: ({params, search}) => {
		throw redirect({
			to: '/operate-carbon/processes/$processInstanceId/history',
			params,
			search,
			replace: true,
		});
	},
});

export {Route};
