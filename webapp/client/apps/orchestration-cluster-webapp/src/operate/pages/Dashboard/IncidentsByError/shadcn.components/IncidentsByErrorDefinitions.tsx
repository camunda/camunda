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
import type {IncidentProcessInstanceStatisticsByDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {InstancesBar} from '#/operate/components/InstancesBar/shadcn.components/InstancesBar';
import {incidentsByErrorDefinitionsQuery} from '#/operate/pages/Dashboard/IncidentsByError/incidentsByError.queries';
import {truncateErrorMessage} from '#/operate/pages/Dashboard/IncidentsByError/truncateErrorMessage';
import {dashboardTenantId, useDashboardTenants} from '#/operate/pages/Dashboard/processesLinkFilters';
import {useExpansionRefreshToken} from '#/operate/pages/Dashboard/shadcn.components/ExpansionRefreshTokenContext';
import {ExpandedRowErrorFallback} from '#/operate/pages/Dashboard/shadcn.components/ExpandedRowErrorFallback';

type Props = {
	errorHashCode: number;
	errorMessage: string;
	tabIndex?: number;
};

const IncidentsByErrorDefinitions: React.FC<Props> = ({errorHashCode, errorMessage, tabIndex}) => {
	const {t} = useTranslation();
	const {isMultiTenancyEnabled, tenantsById} = useDashboardTenants();
	const {refreshToken, expansionStartToken, refreshSessionId, onDetailContentChange} = useExpansionRefreshToken();
	const {data, error, refetch, isFetching} = useSuspenseQuery(
		incidentsByErrorDefinitionsQuery(errorHashCode, refreshSessionId, expansionStartToken, refreshToken),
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
		return <ExpandedRowErrorFallback message={t('operate.dashboard.incidentDetailsFetchError')} />;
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
			{data.items.map((item: IncidentProcessInstanceStatisticsByDefinition) => {
				const tenantId = dashboardTenantId(item.tenantId, isMultiTenancyEnabled);
				const tenantName = tenantId ? (tenantsById[tenantId] ?? tenantId) : undefined;
				const name = item.processDefinitionName ?? item.processDefinitionId;
				const labelText = tenantName
					? t('operate.dashboard.versionWithTenant', {
							name,
							version: item.processDefinitionVersion,
							tenant: tenantName,
						})
					: `${name} – ${t('operate.dashboard.version', {version: item.processDefinitionVersion})}`;
				const focusKey = `${item.processDefinitionKey}:${item.tenantId}`;

				return (
					<li key={focusKey} className="hover:bg-neutral-background-medium">
						<Link
							to={OPERATE_PROCESSES_BASE}
							search={{
								process: item.processDefinitionId,
								version: item.processDefinitionVersion,
								errorMessage: truncateErrorMessage(errorMessage),
								incidentErrorHashCode: errorHashCode,
								tenantId,
								incidents: true,
								active: false,
								completed: false,
								canceled: false,
								suspended: false,
							}}
							tabIndex={tabIndex ?? 0}
							title={labelText}
							className="block py-1 no-underline"
							data-focus-key={focusKey}
							onFocus={() => {
								focusedLinkKeyRef.current = focusKey;
							}}
						>
							<InstancesBar
								label={{type: 'incident', size: 'small', text: labelText}}
								incidentsCount={item.activeInstancesWithErrorCount}
								size="small"
							/>
						</Link>
					</li>
				);
			})}
		</ul>
	);
};

export {IncidentsByErrorDefinitions};
