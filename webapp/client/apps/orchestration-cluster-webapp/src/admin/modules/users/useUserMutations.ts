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
	CreateUserRequestBody,
	QueryUsersRequestBody,
	UpdateUserRequestBody,
	User,
} from '@camunda/camunda-api-zod-schemas/8.11';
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

function compareUsersBySort(a: User, b: User, queryKey: QueryKey): number {
	const body = queryKey[1] as QueryUsersRequestBody | undefined;
	const [sort] = body?.sort ?? [];
	if (sort === undefined) {
		return 0;
	}

	const valueA = a[sort.field] ?? '';
	const valueB = b[sort.field] ?? '';
	const direction = sort.order === 'DESC' ? -1 : 1;
	return direction * (valueA < valueB ? -1 : valueA > valueB ? 1 : 0);
}

function userMatchesFilter(user: User, filter: QueryUsersRequestBody['filter']): boolean {
	const usernameFilter = filter?.username;
	if (usernameFilter === undefined) {
		return true;
	}
	if (typeof usernameFilter === 'string') {
		return user.username === usernameFilter;
	}

	const pattern = usernameFilter.$like;
	return pattern === undefined || user.username.includes(pattern.replaceAll('*', ''));
}

function canInsertUser(user: User, queryKey: QueryKey, currentItemCount: number): boolean {
	const body = queryKey[1] as QueryUsersRequestBody | undefined;
	return userMatchesFilter(user, body?.filter) && isFirstPageWithRoom(body?.page, currentItemCount);
}

function useUserMutations() {
	const {t} = useTranslation();
	const queryClient = useQueryClient();

	const searchUser = (username: string) => queries.queryUsers({filter: {username}, page: {limit: 1}});

	const invalidateUsers = () => queryClient.invalidateQueries({queryKey: ['users']});

	const reconcileUsers = async (ready: unknown) => {
		if (ready === SUPERSEDED) {
			return;
		}
		if (ready !== undefined) {
			await invalidateUsers();
		} else {
			toast.warning(t('admin.users.changeNotConfirmed'), {description: t('admin.users.changeNotConfirmedDescription')});
		}
	};

	const create = useMutation({
		mutationFn: async (body: CreateUserRequestBody) => {
			const {response, error} = await request(endpoints.createUser(body));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json() as Promise<User>;
		},
		onSuccess: (user) => {
			patchListCaches(queryClient, {
				queryKeyPrefix: ['users'],
				item: user,
				getId: (u: User) => u.username,
				compare: compareUsersBySort,
				canInsert: canInsertUser,
			});
			toast.success(t('admin.users.userCreated', {username: user.username}));

			void waitUntilReady(queryClient, searchUser(user.username), {
				supersedeKey: `user:${user.username}`,
				isReady: ({items}) => items.some((item) => item.username === user.username),
			}).then(reconcileUsers);
		},
		onError: async (error) => {
			toast.error(t('admin.users.createUserFailed'), {description: await getErrorMessage(error)});
		},
	});

	const update = useMutation({
		mutationFn: async (input: {username: string} & UpdateUserRequestBody) => {
			const {response, error} = await request(endpoints.updateUser(input));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json() as Promise<User>;
		},
		onSuccess: (user) => {
			patchListCaches(queryClient, {
				queryKeyPrefix: ['users'],
				item: user,
				getId: (u: User) => u.username,
				compare: compareUsersBySort,
				canInsert: canInsertUser,
			});
			queryClient.setQueryData(queries.getUser(user.username).queryKey, user);
			toast.success(t('admin.users.userUpdated', {username: user.username}));

			void waitUntilReady(queryClient, searchUser(user.username), {
				supersedeKey: `user:${user.username}`,
				isReady: ({items}) =>
					items.some((item) => item.username === user.username && item.name === user.name && item.email === user.email),
			}).then(reconcileUsers);
		},
		onError: async (error) => {
			toast.error(t('admin.users.updateUserFailed'), {description: await getErrorMessage(error)});
		},
	});

	const remove = useMutation({
		mutationFn: async (username: string) => {
			const {error} = await request(endpoints.deleteUser({username}));
			if (error !== null) {
				throw mapQueryError(error);
			}
			return username;
		},
		onSuccess: (username) => {
			removeFromListCaches(queryClient, {queryKeyPrefix: ['users'], id: username, getId: (u: User) => u.username});
			queryClient.removeQueries({queryKey: queries.getUser(username).queryKey});
			toast.success(t('admin.users.userDeleted', {username}));

			const supersedeKey = `user:${username}`;
			const poll = waitUntilReady(queryClient, searchUser(username), {
				supersedeKey,
				holdGeneration: true,
				isReady: ({items}) => items.every((item) => item.username !== username),
			});
			const generation = getSupersedeGeneration(supersedeKey);
			void poll.then(async (ready) => {
				await reconcileUsers(ready);
				if (ready !== undefined && ready !== SUPERSEDED && getSupersedeGeneration(supersedeKey) === generation) {
					removeFromListCaches(queryClient, {queryKeyPrefix: ['users'], id: username, getId: (u: User) => u.username});
				}
				releaseSupersedeGeneration(supersedeKey, generation);
			});
		},
		onError: async (error) => {
			toast.error(t('admin.users.deleteUserFailed'), {description: await getErrorMessage(error)});
		},
	});

	return {create, update, remove};
}

export {useUserMutations};
