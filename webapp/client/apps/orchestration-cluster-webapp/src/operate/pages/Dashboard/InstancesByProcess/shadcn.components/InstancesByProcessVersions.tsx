/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useLayoutEffect, useRef} from 'react';
import {OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {useSuspenseQuery} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import {Link} from '@tanstack/react-router';
import type {ProcessDefinitionInstanceVersionStatistics} from '@camunda/camunda-api-zod-schemas/8.11';
import {InstancesBar} from '#/operate/components/InstancesBar/shadcn.components/InstancesBar';
import {
	instancesByProcessVersionsQuery,
	type DrainingLookup,
} from '#/operate/pages/Dashboard/InstancesByProcess/instancesByProcess.queries';
import {
	dashboardTenantId,
	runningOrAllInstancesFilter,
	useDashboardTenants,
} from '#/operate/pages/Dashboard/processesLinkFilters';
import {useExpansionRefreshToken} from '#/operate/pages/Dashboard/shadcn.components/ExpansionRefreshTokenContext';
import {ExpandedRowErrorFallback} from '#/operate/pages/Dashboard/shadcn.components/ExpandedRowErrorFallback';

type Props = {
	processDefinitionId: string;
	tenantId: string | null;
	drainingDefinitionKeys?: DrainingLookup['byKey'];
	tabIndex?: number;
};

const InstancesByProcessVersions: React.FC<Props> = ({
	processDefinitionId,
	tenantId,
	drainingDefinitionKeys,
	tabIndex,
}) => {
	const {t} = useTranslation();
	const {isMultiTenancyEnabled, tenantsById} = useDashboardTenants();
	const {refreshToken, expansionStartToken, refreshSessionId, onDetailContentChange} = useExpansionRefreshToken();
	const {data, error, refetch, isFetching} = useSuspenseQuery(
		instancesByProcessVersionsQuery(processDefinitionId, tenantId, refreshSessionId, expansionStartToken, refreshToken),
	);
	const listRef = useRef<HTMLUListElement | null>(null);
	const focusedLinkKeyRef = useRef<string | null>(null);
	const lastRefetchedTokenRef = useRef(data.fetchedAtRefreshToken);

	useEffect(() => {
		const latestFetchedToken = Math.max(lastRefetchedTokenRef.current, data.fetchedAtRefreshToken);
		if (refreshToken > 0 && !isFetching && refreshToken > latestFetchedToken) {
			lastRefetchedTokenRef.current = refreshToken;
			void refetch({cancelRefetch: false});
		}
	}, [refreshToken, refetch, isFetching, data.fetchedAtRefreshToken]);

	useLayoutEffect(() => {
		if (focusedLinkKeyRef.current !== null && document.activeElement === document.body) {
			const escapedFocusKey = CSS.escape(focusedLinkKeyRef.current);
			listRef.current?.querySelector<HTMLAnchorElement>(`a[data-focus-key="${escapedFocusKey}"]`)?.focus();
		}

		onDetailContentChange();
	}, [data.items, onDetailContentChange]);

	useEffect(() => {
		const handlePointerDown = (event: PointerEvent) => {
			const target = event.target;
			if (target instanceof Node && !listRef.current?.contains(target)) {
				focusedLinkKeyRef.current = null;
			}
		};

		window.addEventListener('pointerdown', handlePointerDown, {capture: true});
		return () => window.removeEventListener('pointerdown', handlePointerDown, {capture: true});
	}, []);

	if (error !== null) {
		return <ExpandedRowErrorFallback message={t('operate.dashboard.versionDetailsFetchError')} />;
	}

	return (
		<ul
			ref={listRef}
			onBlurCapture={(event) => {
				const nextTarget = event.relatedTarget;
				if (!(nextTarget instanceof Node) || !event.currentTarget.contains(nextTarget)) {
					focusedLinkKeyRef.current = null;
				}
			}}
		>
			{data.items.map((version: ProcessDefinitionInstanceVersionStatistics) => {
				const name = version.processDefinitionName ?? version.processDefinitionId;
				const total = version.activeInstancesWithoutIncidentCount + version.activeInstancesWithIncidentCount;
				const linkTenantId = dashboardTenantId(version.tenantId, isMultiTenancyEnabled);
				const tenantName = linkTenantId ? (tenantsById[linkTenantId] ?? linkTenantId) : undefined;
				const isDraining = !!drainingDefinitionKeys?.has(version.processDefinitionKey);
				const drainingDescription = t('operate.dashboard.drainingDescriptionVersion');
				const labelText = tenantName
					? t('operate.dashboard.instancesInVersionWithTenant', {
							name,
							count: total,
							version: version.processDefinitionVersion,
							tenant: tenantName,
						})
					: `${name} – ${t('operate.dashboard.instancesInVersion', {count: total, version: version.processDefinitionVersion})}`;
				const focusKey = `${version.processDefinitionKey}:${version.tenantId}`;

				return (
					<li key={focusKey} className="hover:bg-neutral-background-medium">
						<Link
							to={OPERATE_PROCESSES_BASE}
							search={{
								process: version.processDefinitionId,
								version: version.processDefinitionVersion,
								tenantId: linkTenantId,
								...runningOrAllInstancesFilter(total),
							}}
							tabIndex={tabIndex ?? 0}
							title={isDraining ? `${labelText} – ${drainingDescription}` : labelText}
							className="block py-1 no-underline"
							data-focus-key={focusKey}
							onFocus={() => {
								focusedLinkKeyRef.current = focusKey;
							}}
						>
							<InstancesBar
								label={{type: 'process', size: 'small', text: labelText}}
								activeInstancesCount={version.activeInstancesWithoutIncidentCount}
								incidentsCount={version.activeInstancesWithIncidentCount}
								isDraining={isDraining}
								drainingDescription={drainingDescription}
								isDrainingIndicatorFocusable={false}
								size="small"
							/>
						</Link>
					</li>
				);
			})}
		</ul>
	);
};

export {InstancesByProcessVersions};
