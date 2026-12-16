/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect} from 'react';
import {useNavigate, useRouterState} from '@tanstack/react-router';
import {GenericErrorPage} from '#/shared/pages/GenericErrorPage';
import {hasProcessLevelWaitState} from '#/operate/shared/utils/waitStates';
import {
	isProcessInstanceWaitStateStatisticsEnabled,
	useProcessInstanceWaitStateStatistics,
} from './processInstance.queries';
import {useProcessInstancePage} from './useProcessInstancePage';
import {getDefaultProcessInstanceTab, getProcessInstanceTabPath} from './processInstanceSearch';

const ProcessInstanceDefaultTabRedirect: React.FC = () => {
	const navigate = useNavigate();
	const isNavigating = useRouterState({select: ({status}) => status === 'pending'});
	const {processInstanceId, processInstance, selection} = useProcessInstancePage();
	const {data, isPending, isFetching, isError, refetch} = useProcessInstanceWaitStateStatistics(processInstance);
	const isEnabled = isProcessInstanceWaitStateStatisticsEnabled(processInstance);

	useEffect(() => {
		if (isNavigating || (isEnabled && (isPending || isFetching || isError))) {
			return;
		}

		const tab = getDefaultProcessInstanceTab(processInstance, selection, {
			isProcessLevelWaiting: hasProcessLevelWaitState(data, processInstance.processDefinitionId),
		});

		void navigate({
			to: getProcessInstanceTabPath(tab),
			params: {processInstanceId},
			search: true,
			hash: true,
			replace: true,
		});
	}, [
		navigate,
		isNavigating,
		processInstance,
		processInstanceId,
		selection,
		data,
		isPending,
		isFetching,
		isError,
		isEnabled,
	]);

	if (isEnabled && isError) {
		return <GenericErrorPage reset={() => void refetch()} />;
	}

	return null;
};

export {ProcessInstanceDefaultTabRedirect};
