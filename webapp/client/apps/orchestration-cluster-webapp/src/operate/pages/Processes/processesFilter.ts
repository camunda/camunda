/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {SearchMiddleware} from '@tanstack/react-router';
import type {
	ProcessInstanceState,
	QueryProcessInstancesRequestBody,
	QuerySortOrder,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {z} from 'zod';
import {parseIds} from '#/operate/shared/utils/parseIds';
import {createSortSearchParamSchema} from '#/shared/sortSearchParam';
import {normalizeSortOrder} from '#/operate/shared/utils/normalizeSortOrder';
import {decodeAdvancedStringFilter} from '#/operate/shared/utils/advancedStringFilter';
import {isSpecificTenant} from '#/operate/shared/utils/isSpecificTenant';
import {toVariableEntry, type VariableCondition} from './VariablesFilter/variableConditions';

type ProcessInstancesFilter = NonNullable<QueryProcessInstancesRequestBody['filter']>;
type ProcessInstancesSort = NonNullable<QueryProcessInstancesRequestBody['sort']>;
type ProcessInstancesSortField = ProcessInstancesSort[number]['field'];

type ProcessesSearch = {
	process?: string;
	version?: number;
	suspendedDefinitions?: boolean;
	elementId?: string;
	tenantId?: string;
	processInstanceKey?: string;
	parentProcessInstanceKey?: string;
	businessId?: string;
	variable?: VariableCondition[];
	batchOperationKey?: string;
	errorMessage?: string;
	incidentErrorHashCode?: number;
	hasRetriesLeft?: boolean;
	startDateFrom?: string;
	startDateTo?: string;
	endDateFrom?: string;
	endDateTo?: string;
	active: boolean;
	incidents: boolean;
	completed: boolean;
	canceled: boolean;
	suspended: boolean;
	sort?: string;
};

const processesSearchDefaults = {
	active: false,
	incidents: false,
	completed: false,
	canceled: false,
	suspended: false,
};

const processesSearchSchema = z
	.object({
		process: z.string().optional(),
		version: z.union([z.number().int().positive(), z.literal('all')]).optional(),
		processDefinitionId: z.string().optional(),
		processDefinitionVersion: z
			.union([z.number().int().positive(), z.literal('all')])
			.optional()
			.catch(undefined),
		suspendedDefinitions: z.boolean().optional(),
		elementId: z.string().optional(),
		tenantId: z.string().optional(),
		processInstanceKey: z.string().optional(),
		parentProcessInstanceKey: z.string().optional(),
		businessId: z.string().optional(),
		batchOperationKey: z.string().optional(),
		errorMessage: z.string().optional(),
		incidentErrorHashCode: z.number().int().optional().catch(undefined),
		hasRetriesLeft: z.boolean().optional(),
		startDateFrom: z.string().optional(),
		startDateTo: z.string().optional(),
		endDateFrom: z.string().optional(),
		endDateTo: z.string().optional(),
		active: z.boolean().default(processesSearchDefaults.active),
		incidents: z.boolean().default(processesSearchDefaults.incidents),
		completed: z.boolean().default(processesSearchDefaults.completed),
		canceled: z.boolean().default(processesSearchDefaults.canceled),
		suspended: z.boolean().default(processesSearchDefaults.suspended),
		sort: z.string().optional().transform(normalizeSortOrder),
	})
	.transform(({processDefinitionId, processDefinitionVersion, version, ...search}) => {
		const resolvedVersion = version ?? processDefinitionVersion;
		return {
			...search,
			process: search.process ?? processDefinitionId,
			version: resolvedVersion === 'all' ? undefined : resolvedVersion,
		};
	});

function withCanonicalProcessesSearch(search: Record<string, unknown>): Record<string, unknown> {
	const {process, version} = processesSearchSchema.parse(search);
	return {
		...search,
		process,
		version,
		processDefinitionId: undefined,
		processDefinitionVersion: undefined,
	};
}

const stripLegacyProcessFilters: SearchMiddleware<z.output<typeof processesSearchSchema>> = ({search, next}) => {
	const withoutAliases = {...search, processDefinitionId: undefined, processDefinitionVersion: undefined};
	return next(withoutAliases);
};

// The route schema types the date params as plain strings, so a hand-edited URL can carry
// something `Date` cannot parse. Drop the bound rather than letting `toISOString` throw and
// take the whole page down with it.
function toISO(value: string | undefined): string | undefined {
	if (!value) {
		return undefined;
	}
	const date = new Date(value);
	return Number.isNaN(date.getTime()) ? undefined : date.toISOString();
}

function getSelectedStates({active, completed, canceled}: ProcessesSearch): ProcessInstanceState[] {
	const states: ProcessInstanceState[] = [];
	if (active) {
		states.push('ACTIVE');
	}
	if (completed) {
		states.push('COMPLETED');
	}
	if (canceled) {
		states.push('TERMINATED');
	}
	return states;
}

function buildStateCriterion(states: ProcessInstanceState[]): ProcessInstancesFilter['state'] {
	return states.length === 1 ? {$eq: states[0]!} : {$in: states};
}

/**
 * `incidents` is never scoped to a state: an instance keeps its incident regardless of the state
 * it is in, so it must stay visible even when only non-active states are selected. `suspended` is
 * its own branch rather than a member of `getSelectedStates` because a suspended instance must
 * stay visible independently of the active/completed/canceled selection, and is excluded from the
 * incidents branch to avoid asserting two contradictory states for the same instance. Mirrors
 * legacy's `buildStateFilter`.
 */
function buildStateFilter(search: ProcessesSearch): ProcessInstancesFilter {
	const states = getSelectedStates(search);
	const branches: ProcessInstancesFilter[] = [];

	if (states.length > 0) {
		branches.push({state: buildStateCriterion(states), hasIncident: false});
	}
	if (search.suspended) {
		branches.push({state: {$eq: 'SUSPENDED'}});
	}
	if (search.incidents) {
		branches.push(search.suspended ? {hasIncident: true, state: {$neq: 'SUSPENDED'}} : {hasIncident: true});
	}

	if (branches.length === 0) {
		return {};
	}
	return branches.length === 1 ? branches[0]! : {$or: branches};
}

function buildElementFilter(elementId: string, matchActiveElement: boolean): ProcessInstancesFilter {
	return {
		elementId: {$eq: elementId},
		...(matchActiveElement && {elementInstanceState: {$eq: 'ACTIVE' as const}}),
	};
}

/**
 * A finished-state filter looks at elements the instance *executed*, a running-state one at
 * elements currently *active*. When both are selected the two cannot be expressed as one
 * criterion, so each state contributes its own `$or` branch. Mirrors legacy's
 * `buildMixedStateElementFilter`.
 */
function buildMixedStateElementFilter(search: ProcessesSearch, elementId: string): ProcessInstancesFilter {
	const finishedStates = getSelectedStates(search).filter((state) => state !== 'ACTIVE');
	const branches: ProcessInstancesFilter[] = [];

	if (search.active) {
		branches.push({...buildElementFilter(elementId, true), state: {$eq: 'ACTIVE'}, hasIncident: false});
	}
	// A suspended instance's element is still active — the token is merely paused there — so it
	// belongs to the same "active element" bucket as `active`, not the finished-element bucket.
	if (search.suspended) {
		branches.push({...buildElementFilter(elementId, true), state: {$eq: 'SUSPENDED'}});
	}
	if (finishedStates.length > 0) {
		branches.push({
			...buildElementFilter(elementId, false),
			state: buildStateCriterion(finishedStates),
			hasIncident: false,
		});
	}
	if (search.incidents) {
		branches.push({
			...buildElementFilter(elementId, true),
			hasIncident: true,
			...(search.suspended ? {state: {$neq: 'SUSPENDED' as const}} : {}),
		});
	}

	return {$or: branches};
}

function buildStateAndElementFilter(search: ProcessesSearch): ProcessInstancesFilter {
	const stateFilter = buildStateFilter(search);

	if (!search.elementId) {
		return stateFilter;
	}

	const hasFinishedStateFilter = search.completed || search.canceled;
	const hasActiveElementStateFilter = search.active || search.incidents || search.suspended;

	if (hasFinishedStateFilter && hasActiveElementStateFilter) {
		return buildMixedStateElementFilter(search, search.elementId);
	}

	return {...stateFilter, ...buildElementFilter(search.elementId, !hasFinishedStateFilter)};
}

/**
 * Maps route search params into the process-instances search request filter. Returns `undefined`
 * when nothing narrows the result set — no instance state, no batch operation, no element — so the
 * caller skips the request entirely, mirroring legacy's `parseProcessInstancesSearchFilter`.
 */
function mapProcessInstancesFilter(search: ProcessesSearch): ProcessInstancesFilter | undefined {
	const hasStateFilters = search.active || search.incidents || search.completed || search.canceled || search.suspended;

	if (!hasStateFilters && !search.batchOperationKey && !search.elementId) {
		return undefined;
	}

	const filter = buildStateAndElementFilter(search);
	const instanceKeys = search.processInstanceKey ? parseIds(search.processInstanceKey) : [];

	return {
		...filter,
		processDefinitionId: search.process ? {$eq: search.process} : undefined,
		processDefinitionVersion: search.version,
		tenantId: search.tenantId && isSpecificTenant(search.tenantId) ? {$eq: search.tenantId} : undefined,
		processInstanceKey: instanceKeys.length > 0 ? {$in: instanceKeys} : undefined,
		parentProcessInstanceKey: search.parentProcessInstanceKey ? {$eq: search.parentProcessInstanceKey} : undefined,
		batchOperationKey: search.batchOperationKey ? {$eq: search.batchOperationKey} : undefined,
		errorMessage: search.errorMessage ? {$in: [search.errorMessage]} : undefined,
		incidentErrorHashCode: search.incidentErrorHashCode === undefined ? undefined : {$eq: search.incidentErrorHashCode},
		hasRetriesLeft: search.hasRetriesLeft ? true : undefined,
		startDate:
			search.startDateFrom || search.startDateTo
				? {$gt: toISO(search.startDateFrom), $lt: toISO(search.startDateTo)}
				: undefined,
		endDate:
			search.endDateFrom || search.endDateTo
				? {$gt: toISO(search.endDateFrom), $lt: toISO(search.endDateTo)}
				: undefined,
		businessId: search.businessId ? decodeAdvancedStringFilter(search.businessId) : undefined,
		variables: search.variable?.length ? search.variable.map(toVariableEntry) : undefined,
	};
}

type ResolvedProcessInstancesSort = [{field: ProcessInstancesSortField; order: QuerySortOrder}];

const DEFAULT_SORT: ResolvedProcessInstancesSort = [{field: 'startDate', order: 'DESC'}];

// The sortable columns InstancesTable wires up — the app never produces a `sort` value outside
// this set, so anything else can only come from a hand-edited URL.
const SORTABLE_FIELDS = [
	'processDefinitionName',
	'processInstanceKey',
	'processDefinitionVersion',
	'businessId',
	'tenantId',
	'startDate',
	'endDate',
	'parentProcessInstanceKey',
] as const satisfies readonly ProcessInstancesSortField[];

const processInstancesSortSchema = createSortSearchParamSchema(z.enum(SORTABLE_FIELDS));

/**
 * Parses the `sort` search param (`"field+order"`) into the API sort shape, falling back to start
 * date descending when the field or order is missing or unrecognized — mirroring legacy's
 * `parseSortParamsV2`, which validates both parts rather than trusting the URL.
 */
function mapProcessInstancesSort(sort: string | undefined): ResolvedProcessInstancesSort {
	const result = processInstancesSortSchema.safeParse(sort);

	return result.success ? [result.data] : DEFAULT_SORT;
}

export {
	mapProcessInstancesFilter,
	mapProcessInstancesSort,
	processesSearchDefaults,
	processesSearchSchema,
	stripLegacyProcessFilters,
	withCanonicalProcessesSearch,
};
export type {ProcessesSearch};
