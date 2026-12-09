/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useMemo, useRef} from 'react';
import {useQuery} from '@tanstack/react-query';
import {useNavigate} from '@tanstack/react-router';
import type {DecisionDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {queries} from '#/shared/http/queries';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {isSpecificTenant} from '#/operate/shared/utils/isSpecificTenant';
import {decisionDefinitionSelectionOptions, decisionDefinitionsOptions} from '../decisions.queries';
import {useDecisionDefinitionVersions} from '../useDecisionDefinitionVersions';

type Params = {
	decisionDefinitionId?: string;
	decisionDefinitionVersion?: number;
	tenantId?: string;
};

const KEY_SEPARATOR = '##';

type DecisionOption = {
	value: string;
	label: string;
	decisionDefinitionId: string;
	tenantId?: string;
	version?: number;
};

type FallbackSelection = {
	value: string;
	label: string;
};

function useDecisionFilterOptions({decisionDefinitionId, decisionDefinitionVersion, tenantId}: Params) {
	const navigate = useNavigate();
	const isMultiTenancyEnabled = getClientConfig().deployment.isMultiTenancyEnabled;
	const specificTenantId = isSpecificTenant(tenantId) ? tenantId : undefined;
	const definitionsQuery = useQuery(decisionDefinitionsOptions(specificTenantId));
	const selectionQuery = useQuery({
		...decisionDefinitionSelectionOptions({
			decisionDefinitionId,
			decisionDefinitionVersion,
			tenantId: specificTenantId,
		}),
		enabled: decisionDefinitionId !== undefined,
	});
	const versionsQuery = useDecisionDefinitionVersions(decisionDefinitionId, specificTenantId);

	const definitions = useMemo(
		() => [...(definitionsQuery.data ?? []), ...(selectionQuery.data?.items ?? []), ...(versionsQuery.data ?? [])],
		[definitionsQuery.data, selectionQuery.data, versionsQuery.data],
	);

	const {data: tenantNames} = useQuery({
		...queries.getCurrentUser(),
		select: ({tenants}) => Object.fromEntries(tenants.map(({tenantId: id, name}) => [id, name])),
		enabled: isMultiTenancyEnabled,
	});
	const isTenantInLabel = isMultiTenancyEnabled && specificTenantId === undefined;

	const decisionOptions = useMemo<DecisionOption[]>(() => {
		const toOption = ({decisionDefinitionId: id, name, tenantId: definitionTenantId, version}: DecisionDefinition) => {
			const displayName = name ?? id;
			return {
				value: isMultiTenancyEnabled ? `${id}${KEY_SEPARATOR}${definitionTenantId}` : id,
				label: isTenantInLabel
					? `${displayName} - ${tenantNames?.[definitionTenantId] ?? definitionTenantId}`
					: displayName,
				decisionDefinitionId: id,
				tenantId: isMultiTenancyEnabled ? definitionTenantId : undefined,
				version,
			};
		};
		const uniqueOptions = definitions.map(toOption).reduce<Map<string, DecisionOption>>((options, option) => {
			if (!options.has(option.value) || options.get(option.value)?.version === undefined) {
				options.set(option.value, option);
			}
			return options;
		}, new Map<string, DecisionOption>());
		return [...uniqueOptions.values()];
	}, [definitions, isMultiTenancyEnabled, isTenantInLabel, tenantNames]);

	const selectedValue = useMemo(() => {
		if (decisionDefinitionId === undefined) {
			return '';
		}
		if (!isMultiTenancyEnabled) {
			return decisionDefinitionId;
		}
		if (specificTenantId !== undefined) {
			return `${decisionDefinitionId}${KEY_SEPARATOR}${specificTenantId}`;
		}
		const matchingOptions = decisionOptions.filter(({decisionDefinitionId: id}) => id === decisionDefinitionId);
		if (matchingOptions.length === 1) {
			return matchingOptions[0]?.value ?? decisionDefinitionId;
		}
		if (decisionDefinitionVersion === undefined) {
			return decisionDefinitionId;
		}
		const matchingTenants = [
			...new Set(
				definitions
					.filter(
						(definition) =>
							definition.decisionDefinitionId === decisionDefinitionId &&
							definition.version === decisionDefinitionVersion,
					)
					.map(({tenantId: definitionTenantId}) => definitionTenantId),
			),
		];
		if (matchingTenants.length === 1 && matchingTenants[0] !== undefined) {
			return `${decisionDefinitionId}${KEY_SEPARATOR}${matchingTenants[0]}`;
		}
		return decisionDefinitionId;
	}, [
		decisionDefinitionId,
		decisionDefinitionVersion,
		decisionOptions,
		definitions,
		isMultiTenancyEnabled,
		specificTenantId,
	]);

	const comboboxOptions = useMemo(() => decisionOptions.map(({value, label}) => ({value, label})), [decisionOptions]);

	const fallbackSelection = useMemo<FallbackSelection | undefined>(() => {
		if (selectedValue === '' || decisionOptions.some(({value}) => value === selectedValue)) {
			return undefined;
		}
		return {
			value: selectedValue,
			label:
				definitions.find(
					(definition) =>
						definition.decisionDefinitionId === decisionDefinitionId &&
						(decisionDefinitionVersion === undefined || definition.version === decisionDefinitionVersion),
				)?.name ??
				decisionDefinitionId ??
				selectedValue,
		};
	}, [selectedValue, decisionOptions, definitions, decisionDefinitionId, decisionDefinitionVersion]);

	const versions = useMemo<number[]>(() => {
		if (!decisionDefinitionId) {
			return [];
		}
		const versionSet = new Set(
			definitions
				.filter((definition) => definition.decisionDefinitionId === decisionDefinitionId)
				.map(({version}) => version),
		);
		if (decisionDefinitionVersion !== undefined) {
			versionSet.add(decisionDefinitionVersion);
		}
		return [...versionSet].sort((a, b) => b - a);
	}, [definitions, decisionDefinitionId, decisionDefinitionVersion]);

	const isSettled =
		versionsQuery.isSuccess &&
		!versionsQuery.hasNextPage &&
		!versionsQuery.isFetching &&
		definitionsQuery.isSuccess &&
		!definitionsQuery.isFetching;
	const soleVersion = useMemo(() => {
		if (decisionDefinitionId === undefined || decisionDefinitionVersion !== undefined || !isSettled) {
			return undefined;
		}
		const matching = definitions.filter((definition) => definition.decisionDefinitionId === decisionDefinitionId);
		const isUnambiguous =
			new Set(matching.map(({version}) => version)).size === 1 &&
			new Set(matching.map(({tenantId: definitionTenantId}) => definitionTenantId)).size === 1;
		return isUnambiguous ? matching[0]?.version : undefined;
	}, [decisionDefinitionId, decisionDefinitionVersion, isSettled, definitions]);

	const handledSelections = useRef(new Set<string>());
	const selectionKey = `${specificTenantId ?? ''}:${decisionDefinitionId ?? ''}`;
	useEffect(() => {
		if (decisionDefinitionVersion !== undefined) {
			handledSelections.current.add(selectionKey);
		} else if (soleVersion !== undefined && !handledSelections.current.has(selectionKey)) {
			handledSelections.current.add(selectionKey);
			void navigate({to: '.', search: (prev) => ({...prev, decisionDefinitionVersion: soleVersion}), replace: true});
		}
	}, [soleVersion, selectionKey, decisionDefinitionVersion, navigate]);

	return {comboboxOptions, decisionOptions, selectedValue, fallbackSelection, versions};
}

export {useDecisionFilterOptions};
