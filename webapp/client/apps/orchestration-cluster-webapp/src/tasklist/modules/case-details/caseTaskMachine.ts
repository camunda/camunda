/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {assign, emit, fromPromise, setup} from 'xstate';
import {t} from 'i18next';
import type {QueryClient} from '@tanstack/react-query';
import type {UserTask} from '@camunda/camunda-api-zod-schemas/8.11';
import {toast} from '@camunda/design-system';
import {endpoints} from '#/shared/http/endpoints';
import {queries} from '#/shared/http/queries';
import {request, requestErrorSchema} from '#/shared/http/request';
import {parseDenialReason} from '#/tasklist/modules/task-details/parseDenialReason';
import {isTaskTimeoutError} from '#/tasklist/modules/task-details/taskErrorHandling';
import {saveTaskDraft, syncTaskDraft} from '#/tasklist/modules/case-details/taskDraft';

const MAX_POLLS = 20;

type Variables = Record<string, unknown>;

type TaskRef = Pick<UserTask, 'userTaskKey' | 'elementInstanceKey'>;

/** The fields of a task that decide who works on it. */
type TaskAssignment = {
	assignee: string | null;
	state: UserTask['state'];
	isSuspended: boolean;
};

/** What the case worker did that needs them to be the assignee. */
type Intent =
	| {type: 'edit'}
	| {type: 'assign'}
	| {type: 'saveDraft'; variables: Variables}
	| {type: 'complete'; variables: Variables};

type AssignmentFailure = {reason: 'timeout'} | {reason: 'failed'; subtitle?: string};

type MachineInput = {
	queryClient: QueryClient;
	task: TaskRef & TaskAssignment;
	currentUser: string;
	/** The variables that a saved draft holds in the task's local scope, see syncTaskDraft. */
	draftVariableNames: string[];
};

type MachineContext = {
	queryClient: QueryClient;
	taskRef: TaskRef;
	currentUser: string;
	/** The task as the page shows it. */
	task: TaskAssignment;
	intent: Intent | null;
	/** A confirmed takeover replaces the other assignee; a claim fails when someone else was faster. */
	allowOverride: boolean;
	draftVariableNames: Set<string>;
	pollCount: number;
};

type CaseTaskEvent =
	| ({type: 'task.updated'} & TaskAssignment)
	| {type: 'form.edited'}
	| {type: 'assign'}
	| {type: 'draft.save'; variables: Variables}
	| {type: 'task.complete'; variables: Variables}
	| {type: 'takeover.confirm'}
	| {type: 'takeover.cancel'};

type CaseTaskEmitted = {type: 'form.reverted'} | {type: 'completion.ready'; variables: Variables};

const CLOSED_STATES = new Set<UserTask['state']>(['COMPLETING', 'COMPLETED', 'CANCELING', 'CANCELED', 'FAILED']);

function isTaskClosed(task: TaskAssignment): boolean {
	return task.isSuspended || CLOSED_STATES.has(task.state);
}

function toTaskAssignment(task: UserTask): TaskAssignment {
	return {assignee: task.assignee ?? null, state: task.state, isSuspended: task.isSuspended};
}

function getIntent(event: CaseTaskEvent): Intent | null {
	switch (event.type) {
		case 'form.edited':
			return {type: 'edit'};
		case 'assign':
			return {type: 'assign'};
		case 'draft.save':
			return {type: 'saveDraft', variables: event.variables};
		case 'task.complete':
			return {type: 'complete', variables: event.variables};
		default:
			return null;
	}
}

function getIntentVariables(intent: Intent | null): Variables {
	return intent?.type === 'saveDraft' || intent?.type === 'complete' ? intent.variables : {};
}

async function getAssignmentFailure(error: unknown): Promise<AssignmentFailure> {
	const parsed = requestErrorSchema.safeParse(error);

	if (!parsed.success || parsed.data.variant !== 'failed-response') {
		return {reason: 'failed'};
	}

	const {response} = parsed.data;

	if (response.status === 403) {
		return {reason: 'failed', subtitle: t('tasklist.taskActionForbidden')};
	}

	const body: unknown = await response.json().catch(() => undefined);

	return isTaskTimeoutError(body)
		? {reason: 'timeout'}
		: {reason: 'failed', subtitle: parseDenialReason(body, 'assignment')};
}

const assignTaskLogic = fromPromise<void, {userTaskKey: string; assignee: string; allowOverride: boolean}>(
	async ({input}) => {
		const {error} = await request(endpoints.assignTask(input));

		if (error !== null) {
			throw await getAssignmentFailure(error);
		}
	},
);

const fetchUserTaskLogic = fromPromise<UserTask, {queryClient: QueryClient; userTaskKey: string}>(async ({input}) =>
	input.queryClient.fetchQuery(queries.getUserTask(input.userTaskKey)),
);

const saveDraftLogic = fromPromise<boolean, {queryClient: QueryClient; taskRef: TaskRef; variables: Variables}>(
	async ({input}) => saveTaskDraft(input.queryClient, input.taskRef, input.variables),
);

const syncDraftLogic = fromPromise<void, {taskRef: TaskRef; draftVariableNames: Set<string>; variables: Variables}>(
	async ({input}) => syncTaskDraft(input.taskRef, input.draftVariableNames, input.variables),
);

const shownTask = ({context}: {context: MachineContext}) => context.task;
const fetchedTask = ({event}: {event: {output: UserTask}}) => toTaskAssignment(event.output);

const verify = {target: '#caseTask.EnsuringAssignee.Verifying', actions: 'storeIntent'} as const;
const claim = {target: '#caseTask.EnsuringAssignee.Requesting', actions: ['storeIntent', 'prepareClaim']} as const;
const confirmTakeover = {target: '#caseTask.ConfirmingTakeover', actions: 'storeIntent'} as const;

/**
 * Makes the case worker the assignee of a task when they work on it, so the case page needs no assign button:
 * - an unassigned task is claimed on the first edit of its form, without asking;
 * - a task of someone else is taken over on the first edit, or on "Assign to me", after the case worker confirms;
 *   cancelling an edit reverts the form;
 * - saving a draft and completing first check the assignee on the server, then claim or take over the same way.
 */
const caseTaskMachine = setup({
	types: {
		context: {} as MachineContext,
		input: {} as MachineInput,
		events: {} as CaseTaskEvent,
		emitted: {} as CaseTaskEmitted,
		tags: {} as 'status:assigning',
	},
	actors: {
		assignTask: assignTaskLogic,
		fetchUserTask: fetchUserTaskLogic,
		saveDraft: saveDraftLogic,
		syncDraft: syncDraftLogic,
	},
	guards: {
		isClosed: (_, task: TaskAssignment) => isTaskClosed(task),
		isUnassigned: (_, task: TaskAssignment) => task.assignee === null,
		isAssignedToMe: ({context}, task: TaskAssignment) => task.assignee === context.currentUser,
		/** The completion of a task needs it assigned to the case worker and out of any transition. */
		isAssignmentSettled: ({context}, task: TaskAssignment) =>
			task.assignee === context.currentUser && task.state === 'CREATED' && !task.isSuspended,
		isIntent: ({context}, params: {type: Intent['type']}) => context.intent?.type === params.type,
		isTimeout: (_, params: {error: unknown}) => (params.error as AssignmentFailure | undefined)?.reason === 'timeout',
		hasWaitedTooLong: ({context}) => context.pollCount >= MAX_POLLS,
	},
	actions: {
		updateTask: assign(({context, event}) =>
			event.type === 'task.updated'
				? {task: {assignee: event.assignee, state: event.state, isSuspended: event.isSuspended}}
				: {task: context.task},
		),
		storeIntent: assign(({context, event}) => ({intent: getIntent(event) ?? context.intent})),
		clearIntent: assign({intent: null}),
		prepareClaim: assign({allowOverride: false}),
		prepareTakeover: assign({allowOverride: true}),
		rememberDraftVariables: assign(({context}) => ({
			draftVariableNames: new Set([...context.draftVariableNames, ...Object.keys(getIntentVariables(context.intent))]),
		})),
		resetPollCount: assign({pollCount: 0}),
		incrementPollCount: assign(({context}) => ({pollCount: context.pollCount + 1})),
		revertForm: emit({type: 'form.reverted'}),
		handOverCompletion: emit(({context}) => ({
			type: 'completion.ready' as const,
			variables: getIntentVariables(context.intent),
		})),
		refreshTask: ({context}) => {
			const {queryClient, taskRef} = context;

			void queryClient.invalidateQueries({queryKey: queries.getUserTask(taskRef.userTaskKey).queryKey});
			void queryClient.invalidateQueries({queryKey: ['userTasks']});
		},
		notifyAssignmentFailure: (_, params: {error: unknown}) => {
			const failure = params.error as AssignmentFailure | undefined;

			toast.error(t('tasklist.taskDetailsTaskAssignmentError'), {
				description: failure?.reason === 'failed' ? failure.subtitle : undefined,
			});
		},
		notifyAssignmentSlow: () => {
			toast.info(t('tasklist.caseTaskAssignmentSlow'));
		},
		notifyTaskClosed: () => {
			toast.error(t('tasklist.caseTaskNotOpen'));
		},
		notifyDraftSaved: (_, params: {isVisible: boolean}) => {
			toast.success(t(params.isVisible ? 'tasklist.caseTaskDraftSaved' : 'tasklist.caseTaskDraftSavedNotVisibleYet'));
		},
		notifyDraftSaveFailure: () => {
			toast.error(t('tasklist.taskDetailsSaveDraftFailedMessage'));
		},
		notifyDraftSyncFailure: () => {
			toast.error(t('tasklist.caseTaskDraftSyncFailed'));
		},
	},
	delays: {
		POLL_DELAY: ({context}) => Math.min(500 * 2 ** context.pollCount, 2000),
	},
}).createMachine({
	id: 'caseTask',
	context: ({input}) => ({
		queryClient: input.queryClient,
		taskRef: {userTaskKey: input.task.userTaskKey, elementInstanceKey: input.task.elementInstanceKey},
		currentUser: input.currentUser,
		task: {assignee: input.task.assignee, state: input.task.state, isSuspended: input.task.isSuspended},
		intent: null,
		allowOverride: false,
		draftVariableNames: new Set(input.draftVariableNames),
		pollCount: 0,
	}),
	initial: 'Ready',
	on: {
		'task.updated': {actions: 'updateTask'},
	},
	states: {
		/** Waits for the case worker; the form is editable unless the task is closed. */
		Ready: {
			initial: 'Deciding',
			on: {
				'task.updated': {target: '.Deciding', actions: 'updateTask'},
			},
			states: {
				Deciding: {
					always: [
						{guard: {type: 'isClosed', params: shownTask}, target: 'Closed'},
						{guard: {type: 'isAssignedToMe', params: shownTask}, target: 'AssignedToMe'},
						{guard: {type: 'isUnassigned', params: shownTask}, target: 'Unassigned'},
						{target: 'AssignedToOther'},
					],
				},
				Closed: {},
				AssignedToMe: {
					on: {
						'draft.save': verify,
						'task.complete': verify,
					},
				},
				Unassigned: {
					on: {
						'form.edited': claim,
						'draft.save': verify,
						'task.complete': verify,
					},
				},
				AssignedToOther: {
					on: {
						'form.edited': confirmTakeover,
						assign: confirmTakeover,
						'draft.save': verify,
						'task.complete': verify,
					},
				},
			},
		},

		/** Asks the case worker whether to replace the other assignee. */
		ConfirmingTakeover: {
			on: {
				'takeover.confirm': {target: 'EnsuringAssignee.Requesting', actions: 'prepareTakeover'},
				'takeover.cancel': [
					{
						guard: {type: 'isIntent', params: {type: 'edit'}},
						target: 'Ready',
						actions: ['revertForm', 'clearIntent'],
					},
					{target: 'Ready', actions: 'clearIntent'},
				],
			},
		},

		/** The form stays editable; a save or a completion meanwhile replaces an edit or "Assign to me". */
		EnsuringAssignee: {
			initial: 'Verifying',
			on: {
				'draft.save': {actions: 'storeIntent'},
				'task.complete': {actions: 'storeIntent'},
			},
			states: {
				/** Checks the server, because someone else may have taken the task since the page loaded it. */
				Verifying: {
					invoke: {
						src: 'fetchUserTask',
						input: ({context}) => ({queryClient: context.queryClient, userTaskKey: context.taskRef.userTaskKey}),
						onDone: [
							{
								guard: {type: 'isClosed', params: fetchedTask},
								target: '#caseTask.Ready',
								actions: ['notifyTaskClosed', 'clearIntent'],
							},
							{guard: {type: 'isAssignmentSettled', params: fetchedTask}, target: 'Syncing'},
							{guard: {type: 'isAssignedToMe', params: fetchedTask}, target: 'Polling'},
							{guard: {type: 'isUnassigned', params: fetchedTask}, target: 'Requesting', actions: 'prepareClaim'},
							{target: '#caseTask.ConfirmingTakeover'},
						],
						onError: {
							target: '#caseTask.Ready',
							actions: [{type: 'notifyAssignmentFailure', params: ({event}) => ({error: event.error})}, 'clearIntent'],
						},
					},
				},
				Requesting: {
					tags: 'status:assigning',
					invoke: {
						src: 'assignTask',
						input: ({context}) => ({
							userTaskKey: context.taskRef.userTaskKey,
							assignee: context.currentUser,
							allowOverride: context.allowOverride,
						}),
						onDone: {target: 'Polling'},
						onError: [
							{guard: {type: 'isTimeout', params: ({event}) => ({error: event.error})}, target: 'Polling'},
							{
								target: '#caseTask.Ready',
								actions: [
									{type: 'notifyAssignmentFailure', params: ({event}) => ({error: event.error})},
									'clearIntent',
									'refreshTask',
								],
							},
						],
					},
				},
				Polling: {
					tags: 'status:assigning',
					entry: 'resetPollCount',
					initial: 'Fetching',
					states: {
						Fetching: {
							invoke: {
								src: 'fetchUserTask',
								input: ({context}) => ({queryClient: context.queryClient, userTaskKey: context.taskRef.userTaskKey}),
								onDone: [
									{
										guard: {type: 'isAssignmentSettled', params: fetchedTask},
										target: '#caseTask.EnsuringAssignee.Syncing',
									},
									{target: 'Waiting', actions: 'incrementPollCount'},
								],
								onError: {target: 'Waiting', actions: 'incrementPollCount'},
							},
						},
						Waiting: {
							always: {
								guard: 'hasWaitedTooLong',
								target: '#caseTask.Ready',
								actions: ['notifyAssignmentSlow', 'clearIntent', 'refreshTask'],
							},
							after: {POLL_DELAY: {target: 'Fetching'}},
						},
					},
				},
				/**
				 * Waits until the page shows the case worker as the assignee. The completion machine of the page reads
				 * the assignee from there, and refuses to complete before it knows.
				 */
				Syncing: {
					tags: 'status:assigning',
					always: {guard: {type: 'isAssignmentSettled', params: shownTask}, target: '#caseTask.Assigned'},
				},
			},
		},

		/** The case worker is the assignee; runs what they asked for. */
		Assigned: {
			always: [
				{guard: {type: 'isIntent', params: {type: 'saveDraft'}}, target: 'SavingDraft'},
				{guard: {type: 'isIntent', params: {type: 'complete'}}, target: 'PreparingCompletion'},
				{target: 'Ready', actions: 'clearIntent'},
			],
		},

		SavingDraft: {
			invoke: {
				src: 'saveDraft',
				input: ({context}) => ({
					queryClient: context.queryClient,
					taskRef: context.taskRef,
					variables: getIntentVariables(context.intent),
				}),
				onDone: {
					target: 'Ready',
					actions: [
						'rememberDraftVariables',
						{type: 'notifyDraftSaved', params: ({event}) => ({isVisible: event.output})},
						'clearIntent',
					],
				},
				onError: {target: 'Ready', actions: ['notifyDraftSaveFailure', 'clearIntent']},
			},
		},

		PreparingCompletion: {
			invoke: {
				src: 'syncDraft',
				input: ({context}) => ({
					taskRef: context.taskRef,
					draftVariableNames: context.draftVariableNames,
					variables: getIntentVariables(context.intent),
				}),
				onDone: {target: 'Ready', actions: ['handOverCompletion', 'clearIntent']},
				onError: {target: 'Ready', actions: ['notifyDraftSyncFailure', 'clearIntent']},
			},
		},
	},
});

export {caseTaskMachine, isTaskClosed};
export type {Intent};
