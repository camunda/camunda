/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {act, type ReactNode} from 'react';
import {http, HttpResponse} from 'msw';
import {QueryClient, QueryClientProvider, useQuery} from '@tanstack/react-query';
import {cleanup, renderHook} from 'vitest-browser-react';
import {afterEach, describe, expect} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {endpoints} from '@camunda/camunda-api-zod-schemas/8.11';
import {queries} from '#/shared/http/queries';
import {mockCreateUserEndpoint, mockDeleteUserEndpoint} from '#/shared-test-modules/mock-handlers';
import {createUser, createQueryUsersResponse} from '#/shared-test-modules/api-mocks/users';
import {useUserMutations} from './useUserMutations';

describe('useUserMutations', () => {
	afterEach(async () => {
		await cleanup();
	});

	it('should keep a deleted user out of the list when the list refetch still returns it', async ({worker}) => {
		const user = createUser({username: 'john.doe'});
		const listQuery = queries.queryUsers({});
		const queryClient = new QueryClient({defaultOptions: {queries: {retry: false, staleTime: Infinity}}});
		queryClient.setQueryData(listQuery.queryKey, createQueryUsersResponse({items: [user]}));
		const Wrapper = ({children}: {children: ReactNode}) => (
			<QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
		);
		let searchRequests = 0;
		worker.use(
			mockDeleteUserEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			http.post(endpoints.queryUsers.getUrl(), () => {
				searchRequests += 1;
				return searchRequests === 2
					? HttpResponse.json(createQueryUsersResponse({items: [user]}))
					: HttpResponse.json(createQueryUsersResponse({items: []}));
			}),
		);
		const {result} = await renderHook(() => ({mutations: useUserMutations(), list: useQuery(queries.queryUsers({}))}), {
			wrapper: Wrapper,
		});

		await act(async () => {
			await result.current.mutations.remove.mutateAsync('john.doe');
		});

		await expect.poll(() => searchRequests).toBeGreaterThanOrEqual(2);
		await expect.poll(() => result.current.list.isFetching).toBe(false);
		expect(result.current.list.data?.items).toEqual([]);
		expect(result.current.list.data?.page.totalItems).toBe(0);
	});

	it('should keep a user that is recreated while the list refetch after its deletion is pending', async ({worker}) => {
		const user = createUser({username: 'john.doe'});
		const queryClient = new QueryClient({defaultOptions: {queries: {retry: false, staleTime: Infinity}}});
		queryClient.setQueryData(queries.queryUsers({}).queryKey, createQueryUsersResponse({items: [user]}));
		const Wrapper = ({children}: {children: ReactNode}) => (
			<QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
		);
		let searchRequests = 0;
		let releaseDeleteRefetch = () => {};
		const deleteRefetchGate = new Promise<void>((resolve) => {
			releaseDeleteRefetch = resolve;
		});
		worker.use(
			mockDeleteUserEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockCreateUserEndpoint({successResponse: HttpResponse.json(user)}),
			http.post(endpoints.queryUsers.getUrl(), async () => {
				searchRequests += 1;
				if (searchRequests === 1) {
					return HttpResponse.json(createQueryUsersResponse({items: []}));
				}
				if (searchRequests === 2) {
					await deleteRefetchGate;
					return HttpResponse.json(createQueryUsersResponse({items: [user]}));
				}
				return new Promise<Response>(() => {});
			}),
		);
		const {result} = await renderHook(() => ({mutations: useUserMutations(), list: useQuery(queries.queryUsers({}))}), {
			wrapper: Wrapper,
		});

		await act(async () => {
			await result.current.mutations.remove.mutateAsync('john.doe');
		});
		await expect.poll(() => searchRequests).toBe(2);
		await act(async () => {
			await result.current.mutations.create.mutateAsync({username: 'john.doe', password: 'secret123'});
		});
		releaseDeleteRefetch();
		await expect.poll(() => result.current.list.data?.items.map((item) => item.username)).toEqual(['john.doe']);
		await expect.poll(() => searchRequests).toBe(3);
		expect(result.current.list.data?.items.map((item) => item.username)).toEqual(['john.doe']);
	});
});
