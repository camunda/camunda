/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMutation, useQueryClient, type QueryKey} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import {toast} from '@camunda/design-system';
import type {
	CreateRoleRequestBody,
	Role,
	QueryRolesRequestBody,
	UpdateRoleRequestBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {isDuplicateRoleIdError} from './isDuplicateRoleIdError';
import {request} from '#/shared/http/request';
import {getErrorMessage} from '#/shared/http/getErrorMessage';
import {mapQueryError} from '#/shared/http/mapQueryError';
import {endpoints} from '#/shared/http/endpoints';
import {queries} from '#/shared/http/queries';
import {isFirstPageWithRoom, patchListCaches, removeFromListCaches} from '#/shared/http/patchListCaches';
import {
	SUPERSEDED,
	getSupersedeGeneration,
	releaseSupersedeGeneration,
	waitUntilReady,
} from '#/shared/http/waitUntilReady';

function compareRolesBySort(a: Role, b: Role, queryKey: QueryKey): number {
	const body = queryKey[1] as QueryRolesRequestBody | undefined;
	const [sort] = body?.sort ?? [];
	if (sort === undefined) {
		return 0;
	}

	const valueA = a[sort.field];
	const valueB = b[sort.field];
	const direction = sort.order === 'DESC' ? -1 : 1;
	return direction * (valueA < valueB ? -1 : valueA > valueB ? 1 : 0);
}

function canInsertRole(_role: Role, queryKey: QueryKey, currentItemCount: number): boolean {
	const body = queryKey[1] as QueryRolesRequestBody | undefined;
	const [sort] = body?.sort ?? [];
	const isUnfiltered = body?.filter?.roleId === undefined;
	return isUnfiltered && sort?.field !== 'name' && isFirstPageWithRoom(body?.page, currentItemCount);
}

function useRoleMutations() {
	const {t} = useTranslation();
	const queryClient = useQueryClient();

	const searchRole = (roleId: string) => queries.queryRoles({filter: {roleId}, page: {limit: 1}});

	const invalidateRoles = () => queryClient.invalidateQueries({queryKey: ['queryRoles']});

	const reconcileRoles = async (ready: unknown) => {
		if (ready === SUPERSEDED) {
			return;
		}
		if (ready !== undefined) {
			await invalidateRoles();
		} else {
			toast.warning(t('admin.roles.changeNotConfirmed'), {
				description: t('admin.roles.changeNotConfirmedDescription'),
			});
		}
	};

	const create = useMutation({
		mutationFn: async (body: CreateRoleRequestBody) => {
			const {response, error} = await request(endpoints.createRole(body));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json() as Promise<Role>;
		},
		onSuccess: (role) => {
			patchListCaches(queryClient, {
				queryKeyPrefix: ['queryRoles'],
				item: role,
				getId: (role: Role) => role.roleId,
				compare: compareRolesBySort,
				canInsert: canInsertRole,
			});
			toast.success(t('admin.roles.roleCreated', {name: role.name}));

			void waitUntilReady(queryClient, searchRole(role.roleId), {
				supersedeKey: `role:${role.roleId}`,
				isReady: ({items}) => items.some((item) => item.roleId === role.roleId),
			}).then(reconcileRoles);
		},
		onError: async (error) => {
			if (isDuplicateRoleIdError(error)) {
				return;
			}
			toast.error(t('admin.roles.createRoleFailed'), {description: await getErrorMessage(error)});
		},
	});

	const update = useMutation({
		mutationFn: async (input: {roleId: string} & UpdateRoleRequestBody) => {
			const {response, error} = await request(endpoints.updateRole(input));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json() as Promise<Role>;
		},
		onSuccess: (role) => {
			patchListCaches(queryClient, {
				queryKeyPrefix: ['queryRoles'],
				item: role,
				getId: (role: Role) => role.roleId,
				compare: compareRolesBySort,
				canInsert: () => false,
			});
			queryClient.setQueryData(queries.getRole(role.roleId).queryKey, role);
			toast.success(t('admin.roles.roleUpdated', {name: role.name}));

			void waitUntilReady(queryClient, searchRole(role.roleId), {
				supersedeKey: `role:${role.roleId}`,
				isReady: ({items}) =>
					items.some(
						(item) => item.roleId === role.roleId && item.name === role.name && item.description === role.description,
					),
			}).then(reconcileRoles);
		},
		onError: async (error) => {
			toast.error(t('admin.roles.updateRoleFailed'), {description: await getErrorMessage(error)});
		},
	});

	const remove = useMutation({
		mutationFn: async (roleId: string) => {
			const {error} = await request(endpoints.deleteRole({roleId}));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return roleId;
		},
		onSuccess: (roleId) => {
			removeFromListCaches(queryClient, {
				queryKeyPrefix: ['queryRoles'],
				id: roleId,
				getId: (role: Role) => role.roleId,
			});
			toast.success(t('admin.roles.roleDeleted', {roleId}));

			const supersedeKey = `role:${roleId}`;
			const poll = waitUntilReady(queryClient, searchRole(roleId), {
				supersedeKey,
				holdGeneration: true,
				isReady: ({items}) => items.every((item) => item.roleId !== roleId),
			});
			const generation = getSupersedeGeneration(supersedeKey);
			void poll.then(async (ready) => {
				await reconcileRoles(ready);
				if (ready !== undefined && ready !== SUPERSEDED && getSupersedeGeneration(supersedeKey) === generation) {
					removeFromListCaches(queryClient, {
						queryKeyPrefix: ['queryRoles'],
						id: roleId,
						getId: (role: Role) => role.roleId,
					});
				}
				releaseSupersedeGeneration(supersedeKey, generation);
			});
		},
		onError: async (error) => {
			toast.error(t('admin.roles.deleteRoleFailed'), {description: await getErrorMessage(error)});
		},
	});

	return {create, update, remove};
}

export {useRoleMutations};
