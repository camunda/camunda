/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute, redirect} from '@tanstack/react-router';

export const Route = createFileRoute('/_shadcn/_auth/operate/processes/$processInstanceId/$')({
	beforeLoad: ({params, location}) => {
		throw redirect({
			to: '/operate/processes/$processInstanceId',
			params: {processInstanceId: params.processInstanceId},
			search: location.search,
			hash: location.hash,
			replace: true,
		});
	},
});
