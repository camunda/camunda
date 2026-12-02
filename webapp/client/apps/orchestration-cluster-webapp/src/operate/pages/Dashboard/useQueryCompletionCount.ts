/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useState} from 'react';
import {hashKey, useQueryClient, type QueryKey} from '@tanstack/react-query';

const useQueryCompletionCount = (queryKey: QueryKey) => {
	const queryClient = useQueryClient();
	const queryHash = hashKey(queryKey);
	const [completionCount, setCompletionCount] = useState(0);

	useEffect(
		() =>
			queryClient.getQueryCache().subscribe((event) => {
				if (
					event.type === 'updated' &&
					event.query.queryHash === queryHash &&
					(event.action.type === 'success' || event.action.type === 'error')
				) {
					setCompletionCount((current) => current + 1);
				}
			}),
		[queryClient, queryHash],
	);

	return completionCount;
};

export {useQueryCompletionCount};
