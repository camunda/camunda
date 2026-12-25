/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {queryOptions, useQuery} from '@tanstack/react-query';
import type {BatchOperation} from '@camunda/camunda-api-zod-schemas/8.11';
import {request} from '#/shared/http/request';
import {mapQueryError} from '#/shared/http/mapQueryError';
import {endpoints} from '#/shared/http/endpoints';

const POLLING_INTERVAL_MS = 5000;
const MAX_SUMMARY_UPDATES = 24;

type Settlement = 'refreshing' | 'unconfirmed' | 'settled';

function isUnsettled(batchOperation: BatchOperation | undefined) {
	return (
		batchOperation !== undefined &&
		batchOperation.endDate === null &&
		['CREATED', 'ACTIVE', 'COMPLETED', 'PARTIALLY_COMPLETED', 'FAILED'].includes(batchOperation.state)
	);
}

function getBatchOperationOptions(batchOperationKey: string) {
	return queryOptions({
		queryKey: ['batchOperation', batchOperationKey] as const,
		queryFn: async ({signal}): Promise<BatchOperation> => {
			const {response, error} = await request(new Request(endpoints.getBatchOperation({batchOperationKey}), {signal}));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json();
		},
	});
}

function useBatchOperation(batchOperationKey: string) {
	const [refreshes, setRefreshes] = useState({
		key: batchOperationKey,
		updatedAt: 0,
		count: 0,
		unsettled: false,
		itemsRefreshToken: 0,
	});
	const used = refreshes.key === batchOperationKey ? refreshes.count : 0;

	const query = useQuery({
		...getBatchOperationOptions(batchOperationKey),
		refetchInterval: ({state}) =>
			state.status !== 'error' && isUnsettled(state.data) && used < MAX_SUMMARY_UPDATES ? POLLING_INTERVAL_MS : false,
	});
	const {data, dataUpdatedAt} = query;

	if (refreshes.key !== batchOperationKey || (dataUpdatedAt > 0 && dataUpdatedAt !== refreshes.updatedAt)) {
		const previous = refreshes.key === batchOperationKey ? refreshes : undefined;
		setRefreshes({
			key: batchOperationKey,
			updatedAt: dataUpdatedAt,
			count: dataUpdatedAt === 0 ? 0 : (previous?.count ?? 0) + 1,
			unsettled: isUnsettled(data),
			itemsRefreshToken: (previous?.itemsRefreshToken ?? 0) + (previous?.unsettled ? 1 : 0),
		});
	}

	const isPolling = query.status === 'success' && isUnsettled(data) && used < MAX_SUMMARY_UPDATES;
	const settlement: Settlement = isPolling ? 'refreshing' : isUnsettled(data) ? 'unconfirmed' : 'settled';
	const hasUnconfirmedCounts =
		settlement !== 'settled' && data !== undefined && data.operationsCompletedCount + data.operationsFailedCount === 0;

	return {
		data,
		error: query.error,
		settlement,
		itemsRefreshToken: refreshes.key === batchOperationKey ? refreshes.itemsRefreshToken : 0,
		hasUnconfirmedCounts,
	};
}

export {getBatchOperationOptions, useBatchOperation};
export type {Settlement};
