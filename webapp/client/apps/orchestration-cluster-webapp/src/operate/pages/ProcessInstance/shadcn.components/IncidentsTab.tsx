/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {PanelSearchBar} from '#/operate/shared/PanelSearchBar/shadcn.components/PanelSearchBar';
import {PanelTitle} from '#/operate/shared/PanelTitle/shadcn.components/PanelTitle';
import {useIncidentsTab} from '../useIncidentsTab';
import {IncidentsFilter} from './IncidentsFilter';
import {IncidentsTable} from './IncidentsTable';

const IncidentsTab: React.FC = () => {
	const {t} = useTranslation();
	const tab = useIncidentsTab();

	return (
		<section className="flex h-full min-h-0 flex-col" aria-label={t('operate.processInstance.incidents.list')}>
			<PanelSearchBar className="px-4">
				{tab.totalIncidentsCount > 0 && (
					<PanelTitle>
						{tab.hasMoreTotalItems
							? t('operate.shared.panelHeader.resultCountMore', {count: tab.totalIncidentsCount})
							: t('operate.shared.panelHeader.resultCount', {count: tab.totalIncidentsCount})}
					</PanelTitle>
				)}
				<IncidentsFilter />
			</PanelSearchBar>
			<div className="flex min-h-0 flex-1 flex-col p-4">
				<IncidentsTable
					state={tab.state}
					processInstanceKey={tab.processInstanceId}
					tenantId={tab.tenantId}
					incidents={tab.incidents}
					decisionInstancesByElementKey={tab.decisionInstancesByElementKey}
					childInstanceWithIncident={tab.childInstanceWithIncident}
					isProcessInstanceSuspended={tab.isProcessInstanceSuspended}
					hasPreviousPage={tab.hasPreviousPage}
					hasNextPage={tab.hasNextPage}
					isFetchingPreviousPage={tab.isFetchingPreviousPage}
					isFetchingNextPage={tab.isFetchingNextPage}
					onSelect={tab.selectIncident}
					onRetry={() => void tab.refetch()}
					onVerticalScrollStartReach={() => {
						if (!tab.isFetchingNextPage) {
							void tab.fetchPreviousPage();
						}
					}}
					onVerticalScrollEndReach={() => {
						if (!tab.isFetchingPreviousPage) {
							tab.fetchNextPage();
						}
					}}
				/>
			</div>
		</section>
	);
};

export {IncidentsTab};
