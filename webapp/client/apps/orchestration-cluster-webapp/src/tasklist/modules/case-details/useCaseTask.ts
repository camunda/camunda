/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useEffect} from 'react';
import {useActorRef, useSelector} from '@xstate/react';
import {useQueryClient} from '@tanstack/react-query';
import type {UserTask, Variable} from '@camunda/camunda-api-zod-schemas/8.11';
import {caseTaskMachine, isTaskClosed, type Intent} from '#/tasklist/modules/case-details/caseTaskMachine';

type Variables = Record<string, unknown>;

/**
 * Drives the assignment of a case task from what the case worker does with it, see caseTaskMachine.
 * Call it after useTaskCompletion: both learn the task's assignee in an effect, and the completion must know it
 * before this hook hands the completion over.
 */
function useCaseTask({
	task,
	currentUser,
	variables,
	onFormReverted,
	onCompletionReady,
}: {
	task: UserTask;
	currentUser: string;
	variables: Variable[];
	onFormReverted: () => void;
	onCompletionReady: (variables: Variables) => void;
}) {
	const queryClient = useQueryClient();
	const assignee = task.assignee ?? null;
	const actorRef = useActorRef(caseTaskMachine, {
		input: {
			queryClient,
			task: {...task, assignee},
			currentUser,
			draftVariableNames: variables.filter(({scopeKey}) => scopeKey === task.elementInstanceKey).map(({name}) => name),
		},
	});

	useEffect(() => {
		actorRef.send({type: 'task.updated', assignee, state: task.state, isSuspended: task.isSuspended});
	}, [actorRef, assignee, task.state, task.isSuspended]);

	useEffect(() => {
		const subscription = actorRef.on('form.reverted', onFormReverted);

		return () => {
			subscription.unsubscribe();
		};
	}, [actorRef, onFormReverted]);

	useEffect(() => {
		const subscription = actorRef.on('completion.ready', (event) => onCompletionReady(event.variables));

		return () => {
			subscription.unsubscribe();
		};
	}, [actorRef, onCompletionReady]);

	const isEditable = useSelector(actorRef, (snapshot) => !isTaskClosed(snapshot.context.task));
	const takeoverIntent = useSelector(actorRef, (snapshot): Intent['type'] | null =>
		snapshot.matches('ConfirmingTakeover') ? (snapshot.context.intent?.type ?? null) : null,
	);
	const runningIntent = useSelector(actorRef, (snapshot): Intent['type'] | null =>
		snapshot.matches('Ready') || snapshot.matches('ConfirmingTakeover')
			? null
			: (snapshot.context.intent?.type ?? null),
	);
	const canTakeOver = useSelector(actorRef, (snapshot) => snapshot.can({type: 'assign'}));
	const isAssigning = useSelector(actorRef, (snapshot) => snapshot.hasTag('status:assigning'));

	const edit = useCallback(() => actorRef.send({type: 'form.edited'}), [actorRef]);
	const assignToMe = useCallback(() => actorRef.send({type: 'assign'}), [actorRef]);
	const saveDraft = useCallback((variables: Variables) => actorRef.send({type: 'draft.save', variables}), [actorRef]);
	const complete = useCallback(
		(variables: Variables = {}) => actorRef.send({type: 'task.complete', variables}),
		[actorRef],
	);
	const confirmTakeover = useCallback(() => actorRef.send({type: 'takeover.confirm'}), [actorRef]);
	const cancelTakeover = useCallback(() => actorRef.send({type: 'takeover.cancel'}), [actorRef]);

	return {
		isEditable,
		takeoverIntent,
		isAssigning,
		isSavingDraft: runningIntent === 'saveDraft',
		isCompleting: runningIntent === 'complete',
		canTakeOver,
		edit,
		assignToMe,
		saveDraft,
		complete,
		confirmTakeover,
		cancelTakeover,
	};
}

export {useCaseTask};
