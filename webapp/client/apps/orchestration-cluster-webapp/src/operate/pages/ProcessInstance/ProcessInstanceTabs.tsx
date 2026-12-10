/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect} from 'react';
import {Link, useMatchRoute, useNavigate} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {Tag} from '@carbon/react';
import {hasProcessLevelWaitState} from '#/operate/shared/utils/waitStates';
import {
	isProcessInstanceWaitStateStatisticsEnabled,
	useProcessInstanceWaitStateStatistics,
} from './processInstance.queries';
import {useProcessInstanceElementSelection} from './useProcessInstanceElementSelection';
import {useProcessInstancePage} from './useProcessInstancePage';
import {useSelectionIncidentsCount} from './useSelectionIncidentsCount';
import {TabNav} from './processInstanceTabs.styled';

const TAB_PATHS = {
	history: '/operate-carbon/processes/$processInstanceId/history',
	incidents: '/operate-carbon/processes/$processInstanceId/incidents',
	details: '/operate-carbon/processes/$processInstanceId/details',
	variables: '/operate-carbon/processes/$processInstanceId/variables',
	inputMappings: '/operate-carbon/processes/$processInstanceId/input-mappings',
	outputMappings: '/operate-carbon/processes/$processInstanceId/output-mappings',
	listeners: '/operate-carbon/processes/$processInstanceId/listeners',
	'operations-log': '/operate-carbon/processes/$processInstanceId/operations-log',
} as const;

type TabKey = keyof typeof TAB_PATHS;

const ProcessInstanceTabs: React.FC<{isHistoryTabVisible: boolean}> = ({isHistoryTabVisible}) => {
	const {t} = useTranslation();
	const matchRoute = useMatchRoute();
	const navigate = useNavigate();
	const {processInstanceId, processInstance} = useProcessInstancePage();
	const {hasSelection, resolvedElementInstance} = useProcessInstanceElementSelection();
	const {data: waitStateStatistics} = useProcessInstanceWaitStateStatistics(processInstance);
	const incidentsCount = useSelectionIncidentsCount(processInstance);
	const isProcessLevelWaiting = hasProcessLevelWaitState(waitStateStatistics, processInstance.processDefinitionId);

	const tabs: {key: TabKey; label: string; visible: boolean; tag?: number}[] = [
		{key: 'history', label: t('operate.processInstance.history.title'), visible: isHistoryTabVisible},
		{
			key: 'incidents',
			label: t('operate.processInstance.history.incidents'),
			// A call activity or business rule task can have no incident of its own while the incident is below it.
			visible:
				processInstance.hasIncident &&
				(incidentsCount === undefined || incidentsCount > 0 || resolvedElementInstance?.hasIncident === true),
			tag: incidentsCount ?? 0,
		},
		{
			key: 'details',
			label: t('operate.processInstance.history.details'),
			visible: hasSelection || isProcessLevelWaiting,
		},
		{key: 'variables', label: t('operate.processInstance.history.variables'), visible: true},
		{key: 'inputMappings', label: t('operate.processInstance.history.inputMappings'), visible: hasSelection},
		{key: 'outputMappings', label: t('operate.processInstance.history.outputMappings'), visible: hasSelection},
		{key: 'listeners', label: t('operate.processInstance.history.listeners'), visible: true},
		{key: 'operations-log', label: t('operate.processInstance.history.operationsLog'), visible: true},
	];

	const selectedTab = tabs.find(({key}) => matchRoute({to: TAB_PATHS[key]}));
	const isDeferringRedirect =
		!hasSelection && isProcessInstanceWaitStateStatisticsEnabled(processInstance) && waitStateStatistics === undefined;
	const redirectTarget =
		selectedTab !== undefined && selectedTab.key !== 'history' && !selectedTab.visible && !isDeferringRedirect
			? TAB_PATHS[hasSelection || isProcessLevelWaiting ? 'details' : 'variables']
			: null;

	useEffect(() => {
		if (redirectTarget !== null) {
			void navigate({to: redirectTarget, params: {processInstanceId}, search: true, replace: true});
		}
	}, [navigate, redirectTarget, processInstanceId]);

	return (
		<TabNav className="cds--tabs" aria-label={t('operate.processInstance.history.tabs')}>
			<div className="cds--tab--list">
				{tabs
					.filter(({visible}) => visible)
					.map(({key, label, tag}) => (
						<Link
							key={key}
							to={TAB_PATHS[key]}
							params={{processInstanceId}}
							search={true}
							className="cds--tabs__nav-item cds--tabs__nav-link"
							activeOptions={{includeSearch: false}}
							activeProps={{className: 'cds--tabs__nav-item--selected', 'aria-current': 'page'}}
						>
							<div className="cds--tabs__nav-item-label-wrapper">
								<span className="cds--tabs__nav-item-label">{label}</span>
								{tag !== undefined && (
									<Tag size="sm" type="red">
										{tag}
									</Tag>
								)}
							</div>
						</Link>
					))}
			</div>
		</TabNav>
	);
};

export {ProcessInstanceTabs};
