/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {QueryClient, QueryFunction, QueryKey} from '@tanstack/react-query';

type WaitUntilReadyOptions<TData> = {
	isReady?: (data: TData) => boolean;
	retry?: number;
	retryDelay?: number;
	supersedeKey?: string;
	holdGeneration?: boolean;
};

const SUPERSEDED = Symbol('superseded');

const DEFAULT_RETRY = 5;
const DEFAULT_RETRY_DELAY = 1000;

// Each call polls under a private key of its own. A retrying query re-reads its options on every
// attempt, so an observer of the real key re-rendering mid-wait would swap in its own `queryFn` and
// the readiness check would silently stop being applied. And two overlapping calls on a shared key
// would join one in-flight query, so the second call's `isReady` would never run.
let pollSequence = 0;

const latestPollBySupersedeKey = new Map<string, QueryKey>();
const generationBySupersedeKey = new Map<string, number>();
let generationSequence = 0;

function getSupersedeGeneration(supersedeKey: string): number {
	return generationBySupersedeKey.get(supersedeKey) ?? 0;
}

function releaseSupersedeGeneration(supersedeKey: string, generation: number) {
	if (generationBySupersedeKey.get(supersedeKey) === generation) {
		generationBySupersedeKey.delete(supersedeKey);
	}
}

type Query<TData, TQueryKey extends QueryKey> = {
	queryKey: TQueryKey;
	queryFn?: QueryFunction<TData, TQueryKey, never> | undefined;
};

function waitUntilReady<TData, TQueryKey extends QueryKey = QueryKey>(
	queryClient: QueryClient,
	query: Query<TData, TQueryKey>,
	options?: WaitUntilReadyOptions<TData> & {supersedeKey?: undefined},
): Promise<TData | undefined>;
function waitUntilReady<TData, TQueryKey extends QueryKey = QueryKey>(
	queryClient: QueryClient,
	query: Query<TData, TQueryKey>,
	options: WaitUntilReadyOptions<TData>,
): Promise<TData | typeof SUPERSEDED | undefined>;
async function waitUntilReady<TData, TQueryKey extends QueryKey = QueryKey>(
	queryClient: QueryClient,
	query: Query<TData, TQueryKey>,
	{
		isReady = () => true,
		retry = DEFAULT_RETRY,
		retryDelay = DEFAULT_RETRY_DELAY,
		supersedeKey,
		holdGeneration = false,
	}: WaitUntilReadyOptions<TData> = {},
): Promise<TData | typeof SUPERSEDED | undefined> {
	const {queryKey, queryFn} = query;
	if (queryFn === undefined) {
		return undefined;
	}

	const cachedBeforeWait = queryClient.getQueryData(queryKey);
	const pollKey = ['waitUntilReady', ++pollSequence, ...queryKey];
	const generation = ++generationSequence;
	const isSuperseded = () => supersedeKey !== undefined && latestPollBySupersedeKey.get(supersedeKey) !== pollKey;

	if (supersedeKey !== undefined) {
		const previousPollKey = latestPollBySupersedeKey.get(supersedeKey);
		latestPollBySupersedeKey.set(supersedeKey, pollKey);
		generationBySupersedeKey.set(supersedeKey, generation);
		if (previousPollKey !== undefined) {
			void queryClient.cancelQueries({queryKey: previousPollKey});
		}
	}

	try {
		const data = await queryClient.query({
			queryKey: pollKey,
			queryFn: async (context) => {
				const data = await queryFn({...context, queryKey});
				if (!isReady(data)) {
					throw new Error('Not ready yet');
				}
				return data;
			},
			retry,
			retryDelay,
			gcTime: 0,
		});
		if (isSuperseded()) {
			return SUPERSEDED;
		}
		// Skip the write if the real key was updated meanwhile: that entry is newer than this snapshot.
		if (queryClient.getQueryData(queryKey) === cachedBeforeWait) {
			queryClient.setQueryData<TData>(queryKey as QueryKey, data as TData);
		}
		return data;
	} catch {
		return isSuperseded() ? SUPERSEDED : undefined;
	} finally {
		if (supersedeKey !== undefined && !isSuperseded()) {
			latestPollBySupersedeKey.delete(supersedeKey);
			if (!holdGeneration) {
				releaseSupersedeGeneration(supersedeKey, generation);
			}
		}
	}
}

export {waitUntilReady, getSupersedeGeneration, releaseSupersedeGeneration, SUPERSEDED};
