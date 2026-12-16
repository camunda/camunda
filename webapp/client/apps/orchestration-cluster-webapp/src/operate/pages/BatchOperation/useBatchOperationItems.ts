/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useEffect, useRef} from 'react';
import {useInfiniteQuery} from '@tanstack/react-query';
import type {QueryBatchOperationItemsResponseBody} from '@camunda/camunda-api-zod-schemas/8.11';
import {request} from '#/shared/http/request';
import {mapQueryError} from '#/shared/http/mapQueryError';
import {endpoints} from '#/shared/http/endpoints';
import {ForbiddenError} from '#/shared/errors';

const PAGE_LIMIT = 50;

function useBatchOperationItems(batchOperationKey: string, itemsRefreshToken = 0) {
	const query = useInfiniteQuery({
		queryKey: ['batchOperationItems', batchOperationKey] as const,
		queryFn: async ({pageParam}): Promise<QueryBatchOperationItemsResponseBody> => {
			const {response, error} = await request(
				endpoints.queryBatchOperationItems({
					filter: {batchOperationKey},
					sort: [{field: 'processedDate', order: 'DESC'}],
					page: {from: pageParam, limit: PAGE_LIMIT},
				}),
			);
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json();
		},
		initialPageParam: 0,
		getNextPageParam: (lastPage, _, lastPageParam) => {
			const nextPage = lastPageParam + PAGE_LIMIT;
			return nextPage >= lastPage.page.totalItems ? undefined : nextPage;
		},
		getPreviousPageParam: (_, __, firstPageParam) => {
			const previousPage = firstPageParam - PAGE_LIMIT;
			return previousPage < 0 ? undefined : previousPage;
		},
		maxPages: 2,
	});

	const {
		data,
		status,
		isFetching,
		isFetchingPreviousPage,
		hasPreviousPage,
		fetchPreviousPage: fetchPreviousPageNow,
		isFetchingNextPage,
		isFetchNextPageError,
		hasNextPage,
		fetchNextPage: fetchNextPageNow,
		isFetchPreviousPageError,
		refetch,
		error,
	} = query;

	const pendingRefresh = useRef<Promise<unknown>>(undefined);
	const afterPendingRefresh = useCallback(async <T>(load: () => Promise<T>) => {
		await pendingRefresh.current;
		return load();
	}, []);
	const fetchNextPage = useCallback(
		() => afterPendingRefresh(fetchNextPageNow),
		[afterPendingRefresh, fetchNextPageNow],
	);
	const fetchPreviousPage = useCallback(
		() => afterPendingRefresh(fetchPreviousPageNow),
		[afterPendingRefresh, fetchPreviousPageNow],
	);

	const consumedToken = useRef(itemsRefreshToken);
	useEffect(() => {
		if (consumedToken.current >= itemsRefreshToken || isFetching) {
			return;
		}
		if (isFetchNextPageError || isFetchPreviousPageError) {
			return;
		}
		consumedToken.current = itemsRefreshToken;
		if (!(error instanceof ForbiddenError)) {
			const refresh = refetch();
			pendingRefresh.current = refresh;
			void refresh.finally(() => {
				if (pendingRefresh.current === refresh) {
					pendingRefresh.current = undefined;
				}
			});
		}
	}, [itemsRefreshToken, isFetching, isFetchNextPageError, isFetchPreviousPageError, error, refetch]);

	const items = data?.pages.flatMap((page) => page.items) ?? [];
	const totalItems = data?.pages.at(0)?.page.totalItems ?? 0;
	const hasMoreTotalItems = data?.pages.at(0)?.page.hasMoreTotalItems ?? false;

	return {
		status,
		isFetching,
		isFetchingPreviousPage,
		hasPreviousPage,
		fetchPreviousPage,
		isFetchingNextPage,
		isFetchNextPageError,
		hasNextPage,
		fetchNextPage,
		isFetchPreviousPageError,
		refetch,
		items,
		totalItems,
		hasMoreTotalItems,
	};
}

export {useBatchOperationItems};
