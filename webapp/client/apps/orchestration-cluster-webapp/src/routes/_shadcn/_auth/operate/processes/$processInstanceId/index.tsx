/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute, redirect} from '@tanstack/react-router';
import {
	processInstanceQuery,
	processInstanceWaitStateStatisticsQuery,
} from '#/operate/pages/ProcessInstance/processInstance.queries';
import {getDefaultProcessInstanceTab} from '#/operate/pages/ProcessInstance/processInstanceSearch';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {isInstanceRunning} from '#/operate/shared/utils/processInstance';
import {hasProcessLevelWaitState} from '#/operate/shared/utils/waitStates';
import {migrateLegacyProcessSearch} from '#/operate/shared/utils/migrateLegacyProcessSearch';

export const Route = createFileRoute('/_shadcn/_auth/operate/processes/$processInstanceId/')({
	beforeLoad: async ({context: {queryClient}, params, search, location}) => {
		const migratedSearch = migrateLegacyProcessSearch(location);
		if (migratedSearch !== null) {
			throw redirect({
				to: '/operate/processes/$processInstanceId',
				params,
				search: migratedSearch,
				hash: location.hash,
				replace: true,
			});
		}
		const processInstance = await queryClient.ensureQueryData(processInstanceQuery(params.processInstanceId));
		const waitStateStatistics =
			getClientConfig().deployment.isWaitStatesEnabled && isInstanceRunning(processInstance)
				? await queryClient
						.ensureQueryData(processInstanceWaitStateStatisticsQuery(params.processInstanceId))
						.catch(() => [])
				: [];
		const tab = getDefaultProcessInstanceTab(processInstance, search, {
			isProcessLevelWaiting: hasProcessLevelWaitState(waitStateStatistics, processInstance.processDefinitionId),
		});
		const redirectOptions = {params, search: location.search, hash: location.hash, replace: true};

		switch (tab) {
			case 'incidents':
				throw redirect({to: '/operate/processes/$processInstanceId/incidents', ...redirectOptions});
			case 'details':
				throw redirect({to: '/operate/processes/$processInstanceId/details', ...redirectOptions});
			case 'variables':
			default:
				throw redirect({to: '/operate/processes/$processInstanceId/variables', ...redirectOptions});
		}
	},
});
