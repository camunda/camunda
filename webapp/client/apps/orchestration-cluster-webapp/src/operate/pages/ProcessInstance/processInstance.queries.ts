/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {queryOptions, useQuery} from '@tanstack/react-query';
import type {
	GetProcessInstanceWaitStateStatisticsResponseBody,
	ProcessInstance,
	QueryBatchOperationItemsResponseBody,
	QueryProcessInstanceIncidentsResponseBody,
	QueryElementInstancesRequestBody,
	QuerySortOrder,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {request, requestErrorSchema, type RequestError} from '#/shared/http/request';
import {ForbiddenError} from '#/shared/errors';
import {mapQueryError} from '#/shared/http/mapQueryError';
import {endpoints} from '#/shared/http/endpoints';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {isInstanceRunning, shouldPollProcessInstance} from '#/operate/shared/utils/processInstance';

const POLLING_INTERVAL_MS = 5000;
const PROCESS_INSTANCE_INCIDENTS_COUNT_KEY = 'processInstanceIncidentsCount';
const SELECTION_INCIDENTS_COUNT_KEY = 'selectionIncidentsCount';
function historySort(order: QuerySortOrder) {
	return [
		{field: 'startDate', order},
		{field: 'elementInstanceKey', order},
	] satisfies QueryElementInstancesRequestBody['sort'];
}

async function instanceRequest<T>(input: Request, signal: AbortSignal): Promise<T> {
	const {response, error} = await request(new Request(input, {signal}));
	if (error !== null) {
		throw mapQueryError(error);
	}
	return response.json();
}

function instanceLastMigrationQuery(processInstanceKey: string) {
	return queryOptions({
		queryKey: ['instanceLastMigration', processInstanceKey] as const,
		queryFn: async ({signal}): Promise<string | null> => {
			const result = await instanceRequest<QueryBatchOperationItemsResponseBody>(
				endpoints.queryBatchOperationItems({
					filter: {
						processInstanceKey,
						operationType: 'MIGRATE_PROCESS_INSTANCE',
						state: 'COMPLETED',
					},
					sort: [{field: 'processedDate', order: 'DESC'}],
					page: {from: 0, limit: 1},
				}),
				signal,
			);
			return result.items[0]?.processedDate ?? null;
		},
		retry: false,
	});
}

function getResponseStatus(error: unknown) {
	const requestError = requestErrorSchema.safeParse(error);
	return requestError.success ? requestError.data.response?.status : undefined;
}

function isNumericKey(key: string) {
	return /^-?\d+$/.test(key);
}

function processInstanceQuery(processInstanceKey: string) {
	return queryOptions({
		queryKey: ['processInstance', processInstanceKey] as const,
		queryFn: async (): Promise<ProcessInstance> => {
			if (!isNumericKey(processInstanceKey)) {
				throw {
					variant: 'failed-response',
					response: new Response(null, {status: 404}),
					networkError: null,
				} satisfies RequestError;
			}
			const {response, error} = await request(endpoints.getProcessInstance(processInstanceKey));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json();
		},
		staleTime: 500,
		refetchInterval: ({state: {data}}) => (data && shouldPollProcessInstance(data) ? POLLING_INTERVAL_MS : false),
	});
}

function processInstanceIncidentsCountQuery({
	processInstanceKey,
	hasIncident,
}: Pick<ProcessInstance, 'processInstanceKey' | 'hasIncident'>) {
	return queryOptions({
		queryKey: [PROCESS_INSTANCE_INCIDENTS_COUNT_KEY, processInstanceKey] as const,
		enabled: hasIncident,
		queryFn: async (): Promise<number> => {
			const {response, error} = await request(
				endpoints.queryProcessInstanceIncidents(processInstanceKey, {filter: {state: 'ACTIVE'}, page: {limit: 0}}),
			);
			if (error !== null) {
				throw mapQueryError(error);
			}
			const result: QueryProcessInstanceIncidentsResponseBody = await response.json();
			return result.page.totalItems;
		},
		select: (count) => (hasIncident ? count : 0),
		staleTime: POLLING_INTERVAL_MS,
		refetchInterval: POLLING_INTERVAL_MS,
	});
}

function selectionIncidentsCountQuery({
	processInstanceKey,
	elementId,
	elementInstanceKey,
}: {
	processInstanceKey: string;
	elementId?: string;
	elementInstanceKey?: string;
}) {
	return queryOptions({
		queryKey:
			elementId === undefined && elementInstanceKey === undefined
				? ([PROCESS_INSTANCE_INCIDENTS_COUNT_KEY, processInstanceKey] as const)
				: ([SELECTION_INCIDENTS_COUNT_KEY, processInstanceKey, elementId, elementInstanceKey] as const),
		queryFn: async (): Promise<number> => {
			const {response, error} = await request(
				elementInstanceKey === undefined
					? endpoints.queryProcessInstanceIncidents(processInstanceKey, {
							filter: {state: 'ACTIVE', elementId},
							page: {limit: 0},
						})
					: endpoints.queryElementInstanceIncidents(elementInstanceKey, {
							filter: {state: 'ACTIVE'},
							page: {limit: 0},
						}),
			);
			if (error !== null) {
				throw mapQueryError(error);
			}
			const result: QueryProcessInstanceIncidentsResponseBody = await response.json();
			return result.page.totalItems;
		},
		staleTime: POLLING_INTERVAL_MS,
		refetchInterval: POLLING_INTERVAL_MS,
	});
}

function processInstanceWaitStateStatisticsQuery(processInstanceKey: string) {
	return queryOptions({
		queryKey: ['processInstanceWaitStateStatistics', processInstanceKey] as const,
		queryFn: async () => {
			const {response, error} = await request(endpoints.getProcessInstanceWaitStateStatistics(processInstanceKey));
			if (error !== null) {
				throw mapQueryError(error);
			}
			const result: GetProcessInstanceWaitStateStatisticsResponseBody = await response.json();
			return result.items;
		},
		refetchInterval: POLLING_INTERVAL_MS,
	});
}

function getProcessInstanceErrorKind(error: unknown): 'forbidden' | 'notFound' | 'generic' {
	if (error instanceof ForbiddenError) {
		return 'forbidden';
	}
	const status = getResponseStatus(error);
	return status === 400 || status === 404 ? 'notFound' : 'generic';
}

function useProcessInstance(processInstanceKey: string) {
	const query = useQuery({
		...processInstanceQuery(processInstanceKey),
		retry: (failureCount, error) =>
			isNumericKey(processInstanceKey) && getProcessInstanceErrorKind(error) === 'generic' && failureCount < 3,
	});
	const errorKind = query.isError ? getProcessInstanceErrorKind(query.error) : null;

	return {
		query,
		isUnauthorized: errorKind === 'forbidden',
		isNotFound: errorKind === 'notFound',
		isGenericError: errorKind === 'generic',
	};
}
function isProcessInstanceWaitStateStatisticsEnabled(processInstance: ProcessInstance) {
	return getClientConfig().deployment.isWaitStatesEnabled && isInstanceRunning(processInstance);
}

function useProcessInstanceWaitStateStatistics(processInstance: ProcessInstance) {
	const enabled = isProcessInstanceWaitStateStatisticsEnabled(processInstance);
	return useQuery({
		...processInstanceWaitStateStatisticsQuery(processInstance.processInstanceKey),
		enabled,
		select: (statistics) => (enabled ? statistics : []),
	});
}

export {
	POLLING_INTERVAL_MS,
	useProcessInstance,
	PROCESS_INSTANCE_INCIDENTS_COUNT_KEY,
	SELECTION_INCIDENTS_COUNT_KEY,
	getProcessInstanceErrorKind,
	historySort,
	instanceLastMigrationQuery,
	instanceRequest,
	processInstanceQuery,
	processInstanceIncidentsCountQuery,
	selectionIncidentsCountQuery,
	processInstanceWaitStateStatisticsQuery,
	isProcessInstanceWaitStateStatisticsEnabled,
	useProcessInstanceWaitStateStatistics,
};
