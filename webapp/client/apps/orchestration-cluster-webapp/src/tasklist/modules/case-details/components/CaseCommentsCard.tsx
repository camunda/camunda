/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {COMMENT_CONTENT_MAX_LENGTH, type ProcessInstanceComment} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	Button,
	Card,
	CardContent,
	CardDescription,
	CardFooter,
	CardHeader,
	CardTitle,
	EmptyState,
	Label,
	Skeleton,
	Text,
	Textarea,
} from '@camunda/design-system';
import {useCaseComments} from '#/tasklist/modules/case-details/caseData';
import {getCommentCreator} from '#/tasklist/modules/case-details/getCommentCreator';
import {useAddCaseComment} from '#/tasklist/modules/case-details/useAddCaseComment';
import {formatHistoryDate} from '#/tasklist/modules/task-details-history/formatHistoryDate';

const CommentRow: React.FC<{comment: ProcessInstanceComment}> = ({comment}) => {
	const {t} = useTranslation();

	return (
		<li className="flex flex-col gap-1 py-2.5 first:pt-0 last:pb-0">
			<div className="flex min-w-0 items-baseline gap-2">
				<Text variant="label-md-strong" className="truncate text-neutral-foreground-strong">
					{getCommentCreator(t, comment)}
				</Text>
				<time dateTime={comment.creationDate} className="shrink-0 text-xs text-neutral-foreground-subtle">
					{formatHistoryDate(comment.creationDate)}
				</time>
			</div>
			<Text as="p" variant="body-md" className="break-words whitespace-pre-wrap">
				{comment.content}
			</Text>
		</li>
	);
};

const AddCommentForm: React.FC<{processInstanceKey: string}> = ({processInstanceKey}) => {
	const {t} = useTranslation();
	const id = useId();
	const [content, setContent] = useState('');
	const {mutate: addComment, isPending} = useAddCaseComment(processInstanceKey);
	const trimmedContent = content.trim();

	return (
		<form
			className="flex flex-col gap-2"
			onSubmit={(event) => {
				event.preventDefault();
				if (trimmedContent.length === 0) {
					return;
				}
				addComment(trimmedContent, {onSuccess: () => setContent('')});
			}}
		>
			<Label htmlFor={id} className="sr-only">
				{t('tasklist.caseCommentsLabel')}
			</Label>
			<Textarea
				id={id}
				placeholder={t('tasklist.caseCommentsPlaceholder')}
				value={content}
				maxLength={COMMENT_CONTENT_MAX_LENGTH}
				disabled={isPending}
				onChange={(event) => setContent(event.target.value)}
			/>
			<Button type="submit" size="sm" className="self-end" loading={isPending} disabled={trimmedContent.length === 0}>
				{isPending ? t('tasklist.caseCommentsAdding') : t('tasklist.caseCommentsAdd')}
			</Button>
		</form>
	);
};

type Props = {
	processInstanceKey: string;
	/** Whether the case takes new comments, for example not after it ended. */
	canAddComments: boolean;
};

const CaseCommentsCard: React.FC<Props> = ({processInstanceKey, canAddComments}) => {
	const {t} = useTranslation();
	const {data, isPending, isError} = useCaseComments(processInstanceKey);
	const comments = data?.items ?? [];

	return (
		<Card>
			<CardHeader>
				<CardTitle>{t('tasklist.caseCommentsTitle')}</CardTitle>
				<CardDescription>{t('tasklist.caseCommentsDescription')}</CardDescription>
			</CardHeader>
			<CardContent className="flex flex-col gap-4">
				{canAddComments ? <AddCommentForm processInstanceKey={processInstanceKey} /> : null}
				{isPending ? (
					<div className="flex flex-col gap-3" aria-busy="true">
						{Array.from({length: 2}, (_, index) => (
							<Skeleton key={index} className="h-10 w-full" />
						))}
					</div>
				) : isError && data === undefined ? (
					<EmptyState size="sm" heading={t('tasklist.caseCommentsLoadFailed')} />
				) : comments.length === 0 ? (
					<EmptyState size="sm" heading={t('tasklist.caseCommentsEmpty')} />
				) : (
					<ol
						className="flex max-h-[32rem] flex-col divide-y divide-border overflow-y-auto"
						aria-label={t('tasklist.caseCommentsTitle')}
					>
						{comments.map((comment) => (
							<CommentRow key={comment.commentKey} comment={comment} />
						))}
					</ol>
				)}
			</CardContent>
			{data !== undefined && data.page.totalItems > data.items.length ? (
				<CardFooter>
					<span className="text-xs text-neutral-foreground-subtle">
						{t('tasklist.caseCommentsLatestEntries', {count: data.items.length})}
					</span>
				</CardFooter>
			) : null}
		</Card>
	);
};

export {CaseCommentsCard};
