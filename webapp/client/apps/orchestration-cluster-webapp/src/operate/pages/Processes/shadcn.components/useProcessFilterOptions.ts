/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useMemo, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {keepPreviousData, useQuery, useSuspenseQuery} from '@tanstack/react-query';
import {useNavigate} from '@tanstack/react-router';
import type {ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {queries} from '#/shared/http/queries';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {isSpecificTenant} from '#/operate/shared/utils/isSpecificTenant';
import {latestDefinitionsQuery, selectedDefinitionsQuery} from '#/operate/shared/queries/processDefinitions.queries';
import {ENABLE_PROCESS_DEFINITION_SUSPENSION} from '#/shared/feature-flags';
import {useDiagramXml} from '../useDiagramXml';
import {getLatestActiveVersion} from '../getLatestActiveVersion';
import type {ProcessDefinitionSelection} from './processDefinitionSelection';

type Params = {
	process?: string;
	version?: number;
	elementId?: string;
	tenantId?: string;
};

type ProcessItem = {
	id: string;
	processDefinitionId: string;
	tenantId?: string;
	name: string;
	label: string;
	version: number;
};

function useProcessFilterOptions({process, version, elementId, tenantId}: Params) {
	const {t} = useTranslation();
	const navigate = useNavigate();
	const specificTenantId = isSpecificTenant(tenantId) ? tenantId : undefined;
	const isMultiTenancyEnabled = getClientConfig().deployment.isMultiTenancyEnabled;
	const {data} = useSuspenseQuery(latestDefinitionsQuery(specificTenantId));
	const {data: tenantsById} = useQuery({
		...queries.getCurrentUser(),
		select: ({tenants}) => Object.fromEntries(tenants.map(({tenantId, name}) => [tenantId, name])),
		enabled: isMultiTenancyEnabled,
	});
	const {
		data: selectedDefinitions,
		error: selectedDefinitionsError,
		isPending: areDefinitionsPending,
		isFetching: areDefinitionsFetching,
		isError: areDefinitionsError,
		isPlaceholderData: areDefinitionsPlaceholder,
		refetch: refetchSelectedDefinitions,
	} = useQuery({
		...selectedDefinitionsQuery(process ?? '', specificTenantId, {
			retry: false,
			requireComplete: true,
			selectionVersion: version ?? 'all',
		}),
		enabled: Boolean(process),
		placeholderData: keepPreviousData,
		retry: false,
	});
	const areDefinitionsLoading =
		Boolean(process) && (areDefinitionsPending || (areDefinitionsError && areDefinitionsFetching));
	const areDefinitionsReady =
		Boolean(process) && selectedDefinitions !== undefined && !areDefinitionsLoading && !areDefinitionsError;

	const processItems = useMemo<ProcessItem[]>(() => {
		const toItem = (definition: ProcessDefinition): ProcessItem => {
			const name = definition.name ?? definition.processDefinitionId;
			return {
				id: `${definition.processDefinitionId}##${definition.tenantId}`,
				processDefinitionId: definition.processDefinitionId,
				tenantId: definition.tenantId,
				name,
				label:
					isMultiTenancyEnabled && specificTenantId === undefined
						? `${name} - ${tenantsById?.[definition.tenantId] ?? definition.tenantId}`
						: name,
				version: definition.version,
			};
		};
		const items = data.map(toItem).sort((a, b) => a.label.localeCompare(b.label));
		const selected = areDefinitionsReady
			? selectedDefinitions?.find(
					(definition) =>
						definition.processDefinitionId === process &&
						(specificTenantId === undefined || definition.tenantId === specificTenantId),
				)
			: undefined;
		if (selected !== undefined && !items.some(({id}) => id === toItem(selected).id)) {
			items.push(toItem(selected));
		}
		return items;
	}, [data, areDefinitionsReady, isMultiTenancyEnabled, process, selectedDefinitions, specificTenantId, tenantsById]);

	const matchingDefinitions = useMemo(
		() =>
			areDefinitionsReady
				? (selectedDefinitions ?? []).filter(
						(definition) =>
							definition.processDefinitionId === process &&
							(specificTenantId === undefined || definition.tenantId === specificTenantId),
					)
				: [],
		[areDefinitionsReady, process, selectedDefinitions, specificTenantId],
	);

	const versionNumbers = useMemo<(number | 'all')[]>(() => {
		if (!areDefinitionsReady || matchingDefinitions.length === 0) {
			return [];
		}
		const versions = [...new Set(matchingDefinitions.map((def) => def.version))].sort((a, b) => b - a);
		return versions.length > 1 || version === undefined ? ['all', ...versions] : versions;
	}, [areDefinitionsReady, matchingDefinitions, version]);

	const latestActiveVersion = useMemo(() => {
		const latest = getLatestActiveVersion(matchingDefinitions);
		return latest !== undefined && matchingDefinitions.some((definition) => definition.version > latest)
			? latest
			: undefined;
	}, [matchingDefinitions]);
	const getVersionLabel = (item: number) => {
		const definitions = matchingDefinitions.filter((definition) => definition.version === item);
		if (definitions.every((definition) => definition.state === 'DELETED')) {
			return t('operate.operationsLog.filters.deletedVersion', {version: item});
		}
		if (!ENABLE_PROCESS_DEFINITION_SUSPENSION) {
			return String(item);
		}
		if (definitions.every((definition) => definition.state === 'SUSPENDED')) {
			return t('operate.processes.filters.suspendedVersion', {version: item});
		}
		if (item === latestActiveVersion) {
			return t('operate.processes.filters.latestActiveVersion', {version: item});
		}
		return String(item);
	};

	const selectedProcess = useMemo<ProcessItem | null>(() => {
		const candidates = processItems.filter(
			(item) =>
				item.processDefinitionId === process && (specificTenantId === undefined || item.tenantId === specificTenantId),
		);
		const [first] = candidates;
		if (first === undefined || candidates.length === 1) {
			return first ?? null;
		}
		const versionTenants = new Set(
			matchingDefinitions
				.filter((definition) => version === undefined || definition.version === version)
				.map((definition) => definition.tenantId),
		);
		const tenantItem =
			versionTenants.size === 1 ? candidates.find((item) => versionTenants.has(item.tenantId ?? '')) : undefined;
		return tenantItem ?? {...first, id: first.processDefinitionId, tenantId: undefined, label: first.name};
	}, [matchingDefinitions, process, processItems, specificTenantId, version]);

	// A process or version in the URL that matches no definition is dropped, like on the Carbon page.
	const hasMatch =
		matchingDefinitions.length > 0 &&
		(version === undefined || matchingDefinitions.some((definition) => definition.version === version));
	useEffect(() => {
		if (!areDefinitionsReady || areDefinitionsFetching || areDefinitionsPlaceholder || hasMatch) {
			return;
		}
		void navigate({to: '.', search: (prev) => ({...prev, process: undefined, version: undefined}), hash: true});
		notificationsStore.displayNotification({
			kind: 'error',
			title: t('operate.processes.diagramPanel.processNotFoundTitle'),
			isDismissable: true,
			autoRemove: false,
		});
	}, [areDefinitionsReady, areDefinitionsFetching, areDefinitionsPlaceholder, hasMatch, navigate, t]);

	const processDefinitionSelection = useMemo<ProcessDefinitionSelection>(() => {
		const definition =
			version === undefined
				? matchingDefinitions[0]
				: matchingDefinitions.find((candidate) => candidate.version === version);
		if (definition === undefined) {
			return {kind: 'no-match'};
		}
		const tenantCandidates =
			version === undefined
				? matchingDefinitions
				: matchingDefinitions.filter((candidate) => candidate.version === version);
		if (!specificTenantId && tenantCandidates.some((candidate) => candidate.tenantId !== definition.tenantId)) {
			return {
				kind: 'multiple-tenants',
				definition: {name: definition.name, processDefinitionId: definition.processDefinitionId},
			};
		}
		if (version === undefined) {
			return {
				kind: 'all-versions',
				definition: {name: definition.name, processDefinitionId: definition.processDefinitionId},
			};
		}
		return {kind: 'single-version', definition};
	}, [matchingDefinitions, specificTenantId, version]);

	const soleVersion =
		version === undefined &&
		processDefinitionSelection.kind === 'all-versions' &&
		new Set(matchingDefinitions.map((definition) => definition.version)).size === 1
			? matchingDefinitions[0]?.version
			: undefined;
	const handledSelections = useRef(new Set<string>());
	const selectionKey = `${specificTenantId ?? ''}:${process ?? ''}`;
	useEffect(() => {
		if (version !== undefined) {
			handledSelections.current.add(selectionKey);
		}
		if (
			soleVersion === undefined ||
			areDefinitionsFetching ||
			areDefinitionsPlaceholder ||
			handledSelections.current.has(selectionKey)
		) {
			return;
		}
		handledSelections.current.add(selectionKey);
		void navigate({to: '.', search: (prev) => ({...prev, version: soleVersion}), replace: true});
	}, [soleVersion, selectionKey, version, areDefinitionsFetching, areDefinitionsPlaceholder, navigate]);

	// Elements are only selectable once a single, unambiguous definition version is chosen.
	const selectedDefinitionKey =
		processDefinitionSelection.kind === 'single-version'
			? processDefinitionSelection.definition.processDefinitionKey
			: undefined;
	const {
		data: diagramData,
		error: xmlError,
		isError: isXmlError,
		refetch: refetchDiagramXml,
	} = useDiagramXml(selectedDefinitionKey);
	const elementItems = useMemo(
		() =>
			(diagramData?.selectableElements ?? [])
				.map((id) => ({id, label: diagramData?.businessObjects[id]?.name ?? id}))
				.sort((a, b) => {
					const label = a.label.toUpperCase();
					const nextLabel = b.label.toUpperCase();
					return label < nextLabel ? -1 : label > nextLabel ? 1 : 0;
				}),
		[diagramData],
	);
	const selectedElement = useMemo(
		() => elementItems.find((item) => item.id === elementId) ?? (elementId ? {id: elementId, label: elementId} : null),
		[elementItems, elementId],
	);
	const isElementDisabled =
		!areDefinitionsReady || selectedDefinitionKey === undefined || isXmlError || elementItems.length === 0;

	// Changing the process or version invalidates the selected element, so both reset it.
	const selectProcess = (value: string | undefined) => {
		if (value === selectedProcess?.id) {
			return;
		}
		const item = processItems.find(({id}) => id === value);
		void navigate({
			to: '.',
			search: (prev) => ({
				...prev,
				...(isMultiTenancyEnabled && item?.tenantId !== undefined ? {tenantId: item.tenantId} : {}),
				process: item?.processDefinitionId,
				version: item?.version,
				elementId: undefined,
			}),
		});
	};
	const selectVersion = (value: string) => {
		if (value === '') {
			return;
		}
		void navigate({
			to: '.',
			search: (prev) => ({
				...prev,
				version: value === 'all' ? undefined : Number(value),
				elementId: undefined,
			}),
		});
	};
	const selectElement = (value: string | undefined) => {
		void navigate({to: '.', search: (prev) => ({...prev, elementId: value})});
	};

	return {
		selectProcess,
		selectVersion,
		selectElement,
		processItems,
		selectedProcess,
		versionNumbers,
		getVersionLabel,
		processDefinitionSelection,
		areDefinitionsReady,
		areDefinitionsLoading,
		areDefinitionsError,
		areDefinitionsFetching,
		areDefinitionsPlaceholder,
		selectedDefinitionsError,
		refetchSelectedDefinitions,
		selectedDefinitionKey,
		elementItems,
		selectedElement,
		isElementDisabled,
		isXmlError,
		xmlError,
		refetchDiagramXml,
		isMultiTenancyEnabled,
	};
}

type ProcessFilterOptions = ReturnType<typeof useProcessFilterOptions>;

export {useProcessFilterOptions};
export type {ProcessFilterOptions};
