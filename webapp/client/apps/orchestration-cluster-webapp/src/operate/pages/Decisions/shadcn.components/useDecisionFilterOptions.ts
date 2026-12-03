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
import {isSpecificTenant} from '#/operate/shared/utils/isSpecificTenant';
import {decisionDefinitionSelectionOptions, decisionDefinitionsOptions} from '../decisions.queries';
import {useDecisionDefinitionVersions} from '../useDecisionDefinitionVersions';

type Params = {
	decisionDefinitionId?: string;
	decisionDefinitionVersion?: number;
	tenantId?: string;
};

type DecisionOption = {value: string; label: string};

function useDecisionFilterOptions({decisionDefinitionId, decisionDefinitionVersion, tenantId}: Params) {
	const navigate = useNavigate();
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

	const decisionOptions = useMemo<DecisionOption[]>(() => {
		const options = new Map<string, DecisionOption>();
		for (const {decisionDefinitionId: id, name} of definitions) {
			if (!options.has(id)) {
				options.set(id, {value: id, label: name ?? id});
			}
		}
		if (decisionDefinitionId !== undefined && !options.has(decisionDefinitionId)) {
			options.set(decisionDefinitionId, {value: decisionDefinitionId, label: decisionDefinitionId});
		}
		return [...options.values()];
	}, [definitions, decisionDefinitionId]);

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

	const latestVersions = useMemo(() => {
		const byId = new Map<string, number>();
		const ambiguousIds = new Set<string>();
		for (const {decisionDefinitionId: id, version} of definitionsQuery.data ?? []) {
			if (byId.has(id) && byId.get(id) !== version) {
				ambiguousIds.add(id);
			}
			byId.set(id, version);
		}
		ambiguousIds.forEach((id) => byId.delete(id));
		return byId;
	}, [definitionsQuery.data]);

	const {data: loadedVersions, isSuccess, hasNextPage, isFetchingNextPage} = versionsQuery;
	const soleVersion = useMemo(() => {
		if (
			decisionDefinitionId === undefined ||
			decisionDefinitionVersion !== undefined ||
			!isSuccess ||
			hasNextPage ||
			isFetchingNextPage
		) {
			return undefined;
		}
		const matching = loadedVersions.filter((definition) => definition.decisionDefinitionId === decisionDefinitionId);
		const isUnambiguous =
			new Set(matching.map(({version}) => version)).size === 1 &&
			new Set(matching.map(({tenantId: definitionTenantId}) => definitionTenantId)).size === 1;
		return isUnambiguous ? matching[0]?.version : undefined;
	}, [decisionDefinitionId, decisionDefinitionVersion, isSuccess, hasNextPage, isFetchingNextPage, loadedVersions]);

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

	return {decisionOptions, versions, latestVersions};
}

export {useDecisionFilterOptions};
