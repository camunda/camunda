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
import {mockCreateRoleEndpoint, mockDeleteRoleEndpoint} from '#/shared-test-modules/mock-handlers';
import {createRole, createQueryRolesResponse} from '#/shared-test-modules/api-mocks/roles';
import {useRoleMutations} from './useRoleMutations';

describe('useRoleMutations', () => {
	afterEach(async () => {
		await cleanup();
	});

	it('should keep a deleted role out of the list when the list refetch still returns it', async ({worker}) => {
		const role = createRole({roleId: 'qa-role'});
		const listQuery = queries.queryRoles({});
		const queryClient = new QueryClient({defaultOptions: {queries: {retry: false, staleTime: Infinity}}});
		queryClient.setQueryData(listQuery.queryKey, createQueryRolesResponse({items: [role]}));
		const Wrapper = ({children}: {children: ReactNode}) => (
			<QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
		);
		let searchRequests = 0;
		worker.use(
			mockDeleteRoleEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			http.post(endpoints.queryRoles.getUrl(), () => {
				searchRequests += 1;
				return searchRequests === 2
					? HttpResponse.json(createQueryRolesResponse({items: [role]}))
					: HttpResponse.json(createQueryRolesResponse({items: []}));
			}),
		);
		const {result} = await renderHook(() => ({mutations: useRoleMutations(), list: useQuery(queries.queryRoles({}))}), {
			wrapper: Wrapper,
		});

		await act(async () => {
			await result.current.mutations.remove.mutateAsync('qa-role');
		});

		await expect.poll(() => searchRequests).toBeGreaterThanOrEqual(2);
		await expect.poll(() => result.current.list.isFetching).toBe(false);
		expect(result.current.list.data?.items).toEqual([]);
		expect(result.current.list.data?.page.totalItems).toBe(0);
	});

	it('should keep a role that is recreated while the list refetch after its deletion is pending', async ({worker}) => {
		const role = createRole({roleId: 'qa-role'});
		const queryClient = new QueryClient({defaultOptions: {queries: {retry: false, staleTime: Infinity}}});
		queryClient.setQueryData(queries.queryRoles({}).queryKey, createQueryRolesResponse({items: [role]}));
		const Wrapper = ({children}: {children: ReactNode}) => (
			<QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
		);
		let searchRequests = 0;
		let releaseDeleteRefetch = () => {};
		const deleteRefetchGate = new Promise<void>((resolve) => {
			releaseDeleteRefetch = resolve;
		});
		worker.use(
			mockDeleteRoleEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockCreateRoleEndpoint({successResponse: HttpResponse.json(role)}),
			http.post(endpoints.queryRoles.getUrl(), async () => {
				searchRequests += 1;
				if (searchRequests === 1) {
					return HttpResponse.json(createQueryRolesResponse({items: []}));
				}
				if (searchRequests === 2) {
					await deleteRefetchGate;
					return HttpResponse.json(createQueryRolesResponse({items: [role]}));
				}
				return new Promise<Response>(() => {});
			}),
		);
		const {result} = await renderHook(() => ({mutations: useRoleMutations(), list: useQuery(queries.queryRoles({}))}), {
			wrapper: Wrapper,
		});

		await act(async () => {
			await result.current.mutations.remove.mutateAsync('qa-role');
		});
		await expect.poll(() => searchRequests).toBe(2);
		await act(async () => {
			await result.current.mutations.create.mutateAsync({roleId: 'qa-role', name: 'QA role'});
		});
		releaseDeleteRefetch();
		await expect.poll(() => result.current.list.data?.items.map((item) => item.roleId)).toEqual(['qa-role']);
		await expect.poll(() => searchRequests).toBe(3);
		expect(result.current.list.data?.items.map((item) => item.roleId)).toEqual(['qa-role']);
	});
});
