/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {useTranslation} from 'react-i18next';
import {Link} from '@tanstack/react-router';
import {typographyVariants} from '@camunda/design-system';
import {cn} from '#/shared/cn';
import {InstancesBar} from '#/operate/components/InstancesBar/shadcn.components/InstancesBar';
import type {RunningInstancesCount} from '#/operate/pages/Dashboard/useRunningInstancesCount';
import {runningOrAllInstancesFilter} from '#/operate/pages/Dashboard/processesLinkFilters';

type Props = {
	count: RunningInstancesCount;
};

// Keep `font-normal` on both text styles to preserve regular-weight typography.
const MetricPanel: React.FC<Props> = ({count}) => {
	const {t} = useTranslation();

	return (
		<>
			<Link
				data-testid="total-instances-link"
				to={OPERATE_PROCESSES_BASE}
				search={runningOrAllInstancesFilter(count.total)}
				className={cn(typographyVariants({variant: 'heading-lg'}), 'mb-4 inline-block text-foreground hover:underline')}
			>
				{t('operate.dashboard.runningInstancesTotal', {count: count.total})}
			</Link>
			<InstancesBar incidentsCount={count.withIncidents} activeInstancesCount={count.withoutIncidents} size="large" />
			<div className="flex w-full justify-between">
				<Link
					data-testid="incident-instances-link"
					to={OPERATE_PROCESSES_BASE}
					search={{active: false, incidents: true, completed: false, canceled: false, suspended: false}}
					className={cn(typographyVariants({variant: 'heading-md'}), 'font-normal text-foreground hover:underline')}
				>
					{t('operate.dashboard.instancesWithIncident')}
				</Link>
				<Link
					data-testid="active-instances-link"
					to={OPERATE_PROCESSES_BASE}
					search={{active: true, incidents: false, completed: false, canceled: false, suspended: false}}
					className={cn(typographyVariants({variant: 'heading-md'}), 'font-normal text-foreground hover:underline')}
				>
					{t('operate.dashboard.activeInstances')}
				</Link>
			</div>
		</>
	);
};

export {MetricPanel};
