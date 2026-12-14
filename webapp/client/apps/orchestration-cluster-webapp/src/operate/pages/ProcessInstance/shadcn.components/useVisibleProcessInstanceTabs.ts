/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useNavigate} from '@tanstack/react-router';
import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';
import {hasProcessLevelWaitState} from '#/operate/shared/utils/waitStates';
import {
	isProcessInstanceWaitStateStatisticsEnabled,
	useProcessInstanceWaitStateStatistics,
} from '../processInstance.queries';
import {useDiagramXml} from '#/operate/pages/Processes/useDiagramXml';
import {useProcessInstanceElementSelection} from '../useProcessInstanceElementSelection';
import {useProcessInstanceModification} from '../useProcessInstanceModification';
import {useProcessInstancePage} from '../useProcessInstancePage';
import {useSelectionIncidentsCount} from '../useSelectionIncidentsCount';
import {getHiddenTabRedirect, getVisibleProcessInstanceTabs, type ProcessInstanceTab} from './processInstanceTabs';

const REDIRECT_PATHS = {
	incidents: '/operate/processes/$processInstanceId/incidents',
	details: '/operate/processes/$processInstanceId/details',
	variables: '/operate/processes/$processInstanceId/variables',
} as const;

function useVisibleProcessInstanceTabs(activeTab: ProcessInstanceTab, isDesktop: boolean) {
	const navigate = useNavigate();
	const {processInstanceId, processInstance, search} = useProcessInstancePage();
	const {hasSelection, resolvedElementInstance, selectedElementId} = useProcessInstanceElementSelection();
	const {isModificationModeEnabled} = useProcessInstanceModification();
	const {data: diagram, isPending: isDiagramPending} = useDiagramXml(processInstance.processDefinitionKey);
	const {data: waitStateStatistics, isError: isWaitStateError} = useProcessInstanceWaitStateStatistics(processInstance);
	const incidentsCount = useSelectionIncidentsCount(processInstance);
	const isProcessLevelWaiting = hasProcessLevelWaitState(waitStateStatistics, processInstance.processDefinitionId);
	const isWaitStateLoading =
		isProcessInstanceWaitStateStatisticsEnabled(processInstance) &&
		waitStateStatistics === undefined &&
		!isWaitStateError;
	const hasIncidentsTab =
		processInstance.hasIncident &&
		(incidentsCount === undefined || incidentsCount > 0 || resolvedElementInstance?.hasIncident === true);
	const visibleTabs = getVisibleProcessInstanceTabs({
		hasIncidentsTab,
		hasSelection,
		isProcessLevelWaiting,
		isMobile: !isDesktop,
	});
	const redirectTarget = getHiddenTabRedirect({
		activeTab,
		visibleTabs,
		hasSelection,
		isProcessLevelWaiting,
		isWaitStateLoading,
	});

	useEffect(() => {
		if (redirectTarget !== null) {
			void navigate({
				to: REDIRECT_PATHS[redirectTarget],
				params: {processInstanceId},
				search: true,
				hash: true,
				replace: true,
			});
		}
	}, [redirectTarget, navigate, processInstanceId]);

	const isVariableHistoryOpen =
		ENABLE_VARIABLE_HISTORY && search.variableHistory !== undefined && activeTab === 'variables';
	const previousSelection = useRef({
		processInstanceId,
		hasSelection,
		elementId: selectedElementId,
		isVariableHistoryOpen,
	});
	useEffect(() => {
		const previous = previousSelection.current;
		if (previous.processInstanceId !== processInstanceId) {
			previousSelection.current = {
				processInstanceId,
				hasSelection,
				elementId: selectedElementId,
				isVariableHistoryOpen,
			};
			return;
		}
		const isFirstSelection = hasSelection && !previous.hasSelection;
		const hasSwitchedElement =
			previous.elementId !== null && selectedElementId !== null && previous.elementId !== selectedElementId;
		if (hasSwitchedElement && !isFirstSelection && isDiagramPending) {
			return;
		}
		const isSwitchingToCallActivity =
			hasSwitchedElement && diagram?.businessObjects[selectedElementId]?.$type === 'bpmn:CallActivity';
		previousSelection.current = {processInstanceId, hasSelection, elementId: selectedElementId, isVariableHistoryOpen};
		const shouldOpenTab = isFirstSelection || isSwitchingToCallActivity;
		const isHistorySuppressingSelectionNavigation =
			activeTab === 'variables' && (isVariableHistoryOpen || previous.isVariableHistoryOpen);
		if (shouldOpenTab && !isModificationModeEnabled && !isHistorySuppressingSelectionNavigation) {
			void navigate({
				to: REDIRECT_PATHS[hasIncidentsTab ? 'incidents' : 'details'],
				params: {processInstanceId},
				search: true,
				hash: true,
				replace: true,
			});
		}
	}, [
		hasSelection,
		selectedElementId,
		hasIncidentsTab,
		diagram,
		isDiagramPending,
		isModificationModeEnabled,
		isVariableHistoryOpen,
		activeTab,
		navigate,
		processInstanceId,
	]);

	return {visibleTabs, incidentsCount, isActiveTabHidden: !visibleTabs.includes(activeTab)};
}

export {useVisibleProcessInstanceTabs};
