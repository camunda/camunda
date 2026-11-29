/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute} from '@tanstack/react-router';
import {operateRouteGuard} from '#/operate/shared/OperateRouteGuard/operateRouteGuard';

// Migration-time only: the remaining DS pages live at /operate-preview so they can run
// alongside the live Carbon /operate routes without colliding with them. The Dashboard and
// Decisions are already at /operate; the rest move as each page is cut over.
export const Route = createFileRoute('/_shadcn/_auth/operate-preview')({
	...operateRouteGuard,
	head: () => ({
		meta: [
			{
				title: 'Operate - Camunda',
			},
		],
	}),
});
