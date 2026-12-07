/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {QueryClient, QueryObserver} from '@tanstack/react-query';
import {afterEach, describe, expect, it, vi} from 'vitest';
import {SUPERSEDED, getSupersedeGeneration, releaseSupersedeGeneration, waitUntilReady} from './waitUntilReady';

describe('waitUntilReady', () => {
	afterEach(() => {
		vi.useRealTimers();
	});

	it('should resolve immediately when the read succeeds and no readiness check is given', async () => {
		// given
		const queryClient = new QueryClient();

		// when
		const data = await waitUntilReady(queryClient, {
			queryKey: ['waitUntilReady-test-a'],
			queryFn: () => Promise.resolve({value: 1}),
		});

		// then
		expect(data).toEqual({value: 1});
	});

	it('should retry the read until isReady reports true', async () => {
		// given
		vi.useFakeTimers();
		const queryClient = new QueryClient();
		let attempt = 0;
		const queryFn = vi.fn(() => {
			attempt += 1;
			return Promise.resolve({attempt});
		});

		// when
		const promise = waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-b'], queryFn},
			{isReady: (data) => data.attempt >= 3, retry: 5, retryDelay: 100},
		);
		await vi.advanceTimersByTimeAsync(1000);
		const data = await promise;

		// then
		expect(data).toEqual({attempt: 3});
	});

	it('should keep applying isReady when an observer of the same key swaps in its own read', async () => {
		// given
		vi.useFakeTimers();
		const queryClient = new QueryClient();
		const queryKey = ['waitUntilReady-test-observer'];
		const observer = new QueryObserver(queryClient, {queryKey, queryFn: () => Promise.resolve({ready: false})});
		const unsubscribe = observer.subscribe(() => {});

		// when
		const promise = waitUntilReady(
			queryClient,
			{queryKey, queryFn: () => Promise.resolve({ready: false})},
			{isReady: (data) => data.ready, retry: 2, retryDelay: 100},
		);
		await vi.advanceTimersByTimeAsync(1000);
		const data = await promise;
		unsubscribe();

		// then
		expect(data).toBeUndefined();
	});

	it('should write the confirmed data to the real query key', async () => {
		// given
		const queryClient = new QueryClient();
		const queryKey = ['waitUntilReady-test-write'];
		queryClient.setQueryData(queryKey, {value: 'stale'});

		// when
		await waitUntilReady(queryClient, {queryKey, queryFn: () => Promise.resolve({value: 'fresh'})});

		// then
		expect(queryClient.getQueryData(queryKey)).toEqual({value: 'fresh'});
	});

	it('should not overwrite an entry that was updated while it waited', async () => {
		// given
		const queryClient = new QueryClient();
		const queryKey = ['waitUntilReady-test-newer'];
		queryClient.setQueryData(queryKey, {value: 'initial'});

		// when
		await waitUntilReady(queryClient, {
			queryKey,
			queryFn: () => {
				queryClient.setQueryData(queryKey, {value: 'newer'});
				return Promise.resolve({value: 'snapshot'});
			},
		});

		// then
		expect(queryClient.getQueryData(queryKey)).toEqual({value: 'newer'});
	});

	it("should apply each call's own isReady when calls with the same key overlap", async () => {
		// given
		vi.useFakeTimers();
		const queryClient = new QueryClient();
		const queryKey = ['waitUntilReady-test-overlap'];
		let count = 10;
		const queryFn = () => Promise.resolve({count});

		// when
		const first = waitUntilReady(
			queryClient,
			{queryKey, queryFn},
			{isReady: (data) => data.count <= 9, retry: 5, retryDelay: 100},
		);
		const second = waitUntilReady(
			queryClient,
			{queryKey, queryFn},
			{isReady: (data) => data.count <= 8, retry: 5, retryDelay: 100},
		);
		await vi.advanceTimersByTimeAsync(10);
		count = 9;
		await vi.advanceTimersByTimeAsync(250);
		const firstResult = await first;
		const secondSettled = vi.fn();
		void second.then(secondSettled);
		await vi.advanceTimersByTimeAsync(0);

		// then
		expect(firstResult).toEqual({count: 9});
		expect(secondSettled).not.toHaveBeenCalled();

		// when
		count = 8;
		await vi.advanceTimersByTimeAsync(1000);

		// then
		expect(await second).toEqual({count: 8});
	});

	it('should give up quietly once the retry budget is exhausted', async () => {
		// given
		vi.useFakeTimers();
		const queryClient = new QueryClient();

		// when
		const promise = waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-c'], queryFn: () => Promise.resolve({ready: false})},
			{isReady: () => false, retry: 2, retryDelay: 10},
		);
		await vi.advanceTimersByTimeAsync(1000);
		const data = await promise;

		// then
		expect(data).toBeUndefined();
	});

	it('should give up quietly when the underlying read keeps failing', async () => {
		// given
		vi.useFakeTimers();
		const queryClient = new QueryClient();

		// when
		const promise = waitUntilReady(
			queryClient,
			{
				queryKey: ['waitUntilReady-test-d'],
				queryFn: () => Promise.reject(new Error('not found yet')),
			},
			{retry: 2, retryDelay: 10},
		);
		await vi.advanceTimersByTimeAsync(1000);
		const data = await promise;

		// then
		expect(data).toBeUndefined();
	});

	it('should supersede an earlier poll when a later one starts with the same supersedeKey', async () => {
		vi.useFakeTimers();
		const queryClient = new QueryClient();
		const queryKey = ['waitUntilReady-test-supersede'];
		const earlierIsReady = vi.fn(() => false);

		const earlier = waitUntilReady(
			queryClient,
			{queryKey, queryFn: () => Promise.resolve({value: 'earlier'})},
			{isReady: earlierIsReady, retry: 5, retryDelay: 100, supersedeKey: 'entity-a'},
		);
		await vi.advanceTimersByTimeAsync(10);
		const later = waitUntilReady(
			queryClient,
			{queryKey, queryFn: () => Promise.resolve({value: 'later'})},
			{supersedeKey: 'entity-a'},
		);
		await vi.advanceTimersByTimeAsync(1000);

		expect(await earlier).toBe(SUPERSEDED);
		expect(await later).toEqual({value: 'later'});
		expect(queryClient.getQueryData(queryKey)).toEqual({value: 'later'});
		expect(earlierIsReady).toHaveBeenCalledTimes(1);
	});

	it('should not supersede a poll that already finished', async () => {
		const queryClient = new QueryClient();
		const queryKey = ['waitUntilReady-test-finished'];

		const first = await waitUntilReady(
			queryClient,
			{queryKey, queryFn: () => Promise.resolve({value: 1})},
			{supersedeKey: 'entity-b'},
		);
		const second = await waitUntilReady(
			queryClient,
			{queryKey, queryFn: () => Promise.resolve({value: 2})},
			{supersedeKey: 'entity-b'},
		);

		expect(first).toEqual({value: 1});
		expect(second).toEqual({value: 2});
	});

	it('should not supersede polls with different supersedeKeys', async () => {
		vi.useFakeTimers();
		const queryClient = new QueryClient();
		let attempt = 0;

		const first = waitUntilReady(
			queryClient,
			{
				queryKey: ['waitUntilReady-test-keys-a'],
				queryFn: () => Promise.resolve({attempt: ++attempt}),
			},
			{isReady: ({attempt}) => attempt >= 2, retry: 5, retryDelay: 100, supersedeKey: 'entity-c'},
		);
		const second = waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-keys-b'], queryFn: () => Promise.resolve({value: 'b'})},
			{supersedeKey: 'entity-d'},
		);
		await vi.advanceTimersByTimeAsync(1000);

		expect(await first).toEqual({attempt: 2});
		expect(await second).toEqual({value: 'b'});
	});

	it('should type a call with an optional supersedeKey as possibly superseded', async () => {
		const queryClient = new QueryClient();
		const options: {supersedeKey?: string} = {supersedeKey: 'entity-e'};

		const result = await waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-optional-key'], queryFn: () => Promise.resolve({value: 1})},
			options,
		);

		const supersededOrData: {value: number} | typeof SUPERSEDED | undefined = result;
		expect(supersededOrData).toEqual({value: 1});
	});

	it('should release the generation of a finished poll that does not hold it', async () => {
		const queryClient = new QueryClient();

		await waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-release'], queryFn: () => Promise.resolve({value: 1})},
			{supersedeKey: 'entity-f'},
		);

		expect(getSupersedeGeneration('entity-f')).toBe(0);
	});

	it('should keep the generation of a finished poll that holds it until released', async () => {
		const queryClient = new QueryClient();
		const poll = waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-hold'], queryFn: () => Promise.resolve({value: 1})},
			{supersedeKey: 'entity-g', holdGeneration: true},
		);
		const generation = getSupersedeGeneration('entity-g');

		await poll;

		expect(getSupersedeGeneration('entity-g')).toBe(generation);
		releaseSupersedeGeneration('entity-g', generation);
		expect(getSupersedeGeneration('entity-g')).toBe(0);
	});

	it('should not release a generation that a newer poll has replaced', async () => {
		const queryClient = new QueryClient();
		const held = waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-replaced-a'], queryFn: () => Promise.resolve({value: 1})},
			{supersedeKey: 'entity-h', holdGeneration: true},
		);
		const heldGeneration = getSupersedeGeneration('entity-h');
		await held;
		const newer = waitUntilReady(
			queryClient,
			{queryKey: ['waitUntilReady-test-replaced-b'], queryFn: () => Promise.resolve({value: 2})},
			{supersedeKey: 'entity-h', holdGeneration: true},
		);
		const newerGeneration = getSupersedeGeneration('entity-h');

		releaseSupersedeGeneration('entity-h', heldGeneration);

		expect(getSupersedeGeneration('entity-h')).toBe(newerGeneration);
		await newer;
		releaseSupersedeGeneration('entity-h', newerGeneration);
	});
});
