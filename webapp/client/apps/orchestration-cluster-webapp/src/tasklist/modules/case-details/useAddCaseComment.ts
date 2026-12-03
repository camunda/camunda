/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMutation, useQueryClient, type QueryClient} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import type {CreateProcessInstanceCommentResponseBody} from '@camunda/camunda-api-zod-schemas/8.11';
import {toast} from '@camunda/design-system';
import {endpoints} from '#/shared/http/endpoints';
import {queries} from '#/shared/http/queries';
import {request} from '#/shared/http/request';
import {waitUntilReady} from '#/shared/http/waitUntilReady';
import {getCaseCommentsRequestBody} from '#/tasklist/modules/case-details/getCaseRequestBodies';

type CaseComment = {
	commentKey: string;
	/** Whether the comment search returns the new comment yet. */
	isVisible: boolean;
};

/**
 * prototype: cases do not exist in the engine yet, so a case comment belongs to the process instance of the case.
 * Adds the comment, then waits until the search returns it.
 */
async function addCaseComment(
	queryClient: QueryClient,
	processInstanceKey: string,
	content: string,
): Promise<CaseComment> {
	const {response, error} = await request(endpoints.createProcessInstanceComment(processInstanceKey, {content}));

	if (error !== null) {
		throw error;
	}

	const {commentKey} = (await response.json()) as CreateProcessInstanceCommentResponseBody;
	const result = await waitUntilReady(
		queryClient,
		queries.queryProcessInstanceComments(processInstanceKey, getCaseCommentsRequestBody()),
		{isReady: ({items}) => items.some((comment) => comment.commentKey === commentKey)},
	);

	return {commentKey, isVisible: result !== undefined};
}

function useAddCaseComment(processInstanceKey: string) {
	const {t} = useTranslation();
	const queryClient = useQueryClient();

	return useMutation({
		mutationFn: (content: string) => addCaseComment(queryClient, processInstanceKey, content),
		// The new comment on top of the list confirms the write, so only a delay gets a notification.
		onSuccess: ({isVisible}) => {
			if (!isVisible) {
				toast.info(t('tasklist.caseCommentsAddedNotVisibleYet'));
			}
		},
		onError: () => {
			toast.error(t('tasklist.caseCommentsAddFailed'));
		},
	});
}

export {useAddCaseComment};
