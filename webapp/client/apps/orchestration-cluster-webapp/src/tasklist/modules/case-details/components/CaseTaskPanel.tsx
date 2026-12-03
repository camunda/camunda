/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {
	Button,
	Card,
	CardAction,
	CardContent,
	CardDescription,
	CardFooter,
	CardHeader,
	CardTitle,
} from '@camunda/design-system';
import {LoaderCircle, X} from '@camunda/design-system/icons';
import type {AuthenticatedCurrentUser, UserTask, Variable} from '@camunda/camunda-api-zod-schemas/8.11';
import {AssigneeBadge} from '#/tasklist/modules/available-tasks/components/AssigneeBadge';
import {CompleteTaskButton} from '#/tasklist/modules/task-details/components/CompleteTaskButton';
import {useTaskCompletion} from '#/tasklist/modules/task-details/useTaskCompletion';
import {
	TaskDetailsForm,
	type TaskDetailsFormHandle,
} from '#/tasklist/modules/task-details-form/components/TaskDetailsForm';
import {CaseTaskTakeoverDialog} from '#/tasklist/modules/case-details/components/CaseTaskTakeoverDialog';
import {useCaseTask} from '#/tasklist/modules/case-details/useCaseTask';

type Props = {
	task: UserTask;
	currentUser: AuthenticatedCurrentUser;
	formSchema: string | null;
	variables: Variable[];
	onCompleted: () => void;
	onClose: () => void;
};

/** Works a task inside the case page, so that the case worker stays in the case. */
const CaseTaskPanel: React.FC<Props> = ({task, currentUser, formSchema, variables, onCompleted, onClose}) => {
	const {t} = useTranslation();
	const formRef = useRef<TaskDetailsFormHandle>(null);
	const assignee = task.assignee ?? null;
	const {status, isHidden, complete} = useTaskCompletion({
		userTaskKey: task.userTaskKey,
		currentUser: currentUser.username,
		taskState: task.state,
		assignee,
		isSuspended: task.isSuspended,
		onComplete: onCompleted,
	});
	const revertForm = useCallback(() => formRef.current?.reset(), []);
	const {
		isEditable,
		takeoverIntent,
		isAssigning,
		isSavingDraft,
		isCompleting,
		canTakeOver,
		edit,
		assignToMe,
		saveDraft,
		complete: completeCaseTask,
		confirmTakeover,
		cancelTakeover,
	} = useCaseTask({
		task,
		currentUser: currentUser.username,
		variables,
		onFormReverted: revertForm,
		onCompletionReady: complete,
	});
	const completionStatus = isCompleting ? 'active' : status;
	const canWork = isEditable && (status === 'inactive' || status === 'error');
	const isAssignedToOther = assignee !== null && assignee !== currentUser.username;
	const handleSaveDraft = useCallback(async (variables: Record<string, unknown>) => saveDraft(variables), [saveDraft]);

	return (
		<Card className="gap-0 border-[color:var(--info-action-default)] pb-0">
			<CardHeader className="pb-4">
				<CardDescription className="text-xs font-semibold tracking-wide uppercase">
					{t('tasklist.caseCurrentTask')}
				</CardDescription>
				<CardTitle className="text-lg">{task.name || task.elementId}</CardTitle>
				<CardAction className="flex items-center gap-2">
					{isAssigning ? (
						<span role="status" className="flex items-center gap-1.5 text-xs text-neutral-foreground-subtle">
							<LoaderCircle className="size-4 animate-spin" aria-hidden />
							{t('tasklist.taskHeaderAssigning')}
						</span>
					) : (
						<>
							<AssigneeBadge currentUser={currentUser} assignee={assignee} isShortFormat={false} />
							{isAssignedToOther && isEditable ? (
								<Button size="sm" disabled={!canTakeOver} onClick={assignToMe}>
									{t('tasklist.taskDetailsAssignToMe')}
								</Button>
							) : null}
						</>
					)}
					<Button variant="ghost" size="sm" aria-label={t('tasklist.caseCloseTask')} onClick={onClose}>
						<X aria-hidden />
					</Button>
				</CardAction>
			</CardHeader>
			{formSchema === null ? (
				<>
					<CardContent className="pb-4 text-sm text-neutral-foreground-subtle">
						{t('tasklist.caseTaskWithoutForm')}
					</CardContent>
					<CardFooter className="flex justify-end border-t border-border py-3">
						<CompleteTaskButton
							status={completionStatus}
							isHidden={isHidden}
							isDisabled={!canWork}
							isSuspended={task.isSuspended}
							onClick={() => completeCaseTask()}
						/>
					</CardFooter>
				</>
			) : (
				<CardContent className="px-0">
					<TaskDetailsForm
						ref={formRef}
						formSchema={formSchema}
						variables={variables}
						completionStatus={completionStatus}
						isCompletionAllowed={canWork}
						isHidden={isHidden}
						isSuspended={task.isSuspended}
						onSubmit={completeCaseTask}
						onSaveDraft={handleSaveDraft}
						isSavingDraft={isSavingDraft}
						onEdit={edit}
					/>
				</CardContent>
			)}
			<CaseTaskTakeoverDialog
				intent={takeoverIntent}
				assignee={assignee}
				onConfirm={confirmTakeover}
				onCancel={cancelTakeover}
			/>
		</Card>
	);
};

export {CaseTaskPanel};
