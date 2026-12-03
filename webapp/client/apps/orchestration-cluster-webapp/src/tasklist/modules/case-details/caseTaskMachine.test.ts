/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect} from 'vitest';
import {QueryClient} from '@tanstack/react-query';
import {createActor} from 'xstate';
import {http, HttpResponse} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {endpoints, type UserTask} from '@camunda/camunda-api-zod-schemas/8.11';
import {toast} from '@camunda/design-system';
import {it} from '#/vitest-modules/test-extend';
import {createUserTask} from '#/shared-test-modules/api-mocks/user-tasks';
import {caseTaskMachine} from './caseTaskMachine';

const CURRENT_USER = 'demo';
const OTHER_USER = 'jane';

function startCaseTask(worker: SetupWorker, {shown, onServer = shown}: {shown: UserTask; onServer?: UserTask}) {
	let serverTask = onServer;
	const assignments: unknown[] = [];
	const completions: unknown[] = [];
	const reverts: unknown[] = [];

	worker.use(
		http.get(endpoints.getUserTask.getUrl({userTaskKey: ':userTaskKey'}), () => HttpResponse.json(serverTask)),
		http.post(endpoints.assignTask.getUrl({userTaskKey: ':userTaskKey'}), async ({request}) => {
			const body = (await request.json()) as {assignee: string};
			assignments.push(body);
			serverTask = {...serverTask, assignee: body.assignee};
			return new HttpResponse(null, {status: 204});
		}),
	);

	const actor = createActor(caseTaskMachine, {
		input: {
			queryClient: new QueryClient({defaultOptions: {queries: {retry: false}}}),
			task: {...shown, assignee: shown.assignee ?? null},
			currentUser: CURRENT_USER,
			draftVariableNames: [],
		},
	}).start();

	actor.on('completion.ready', ({variables}) => completions.push(variables));
	actor.on('form.reverted', (event) => reverts.push(event));

	const showServerTask = () =>
		actor.send({
			type: 'task.updated',
			assignee: serverTask.assignee ?? null,
			state: serverTask.state,
			isSuspended: serverTask.isSuspended,
		});

	return {actor, assignments, completions, reverts, showServerTask};
}

describe('caseTaskMachine', () => {
	afterEach(() => {
		toast.dismiss();
	});

	it('should claim an unassigned task on the first edit without asking', async ({worker}) => {
		const {actor, assignments, showServerTask} = startCaseTask(worker, {shown: createUserTask({assignee: null})});

		actor.send({type: 'form.edited'});

		expect(actor.getSnapshot().hasTag('status:assigning')).toBe(true);
		await expect.poll(() => assignments).toEqual([{assignee: CURRENT_USER, allowOverride: false}]);
		expect(actor.getSnapshot().matches('ConfirmingTakeover')).toBe(false);

		await expect.poll(() => actor.getSnapshot().matches({EnsuringAssignee: 'Syncing'})).toBe(true);
		showServerTask();
		actor.send({type: 'form.edited'});

		expect(actor.getSnapshot().hasTag('status:assigning')).toBe(false);
		expect(actor.getSnapshot().matches({Ready: 'AssignedToMe'})).toBe(true);
		expect(assignments).toHaveLength(1);
	});

	it('should ask before an edit takes over the task, and revert the form when cancelled', async ({worker}) => {
		const {actor, assignments, reverts} = startCaseTask(worker, {shown: createUserTask({assignee: OTHER_USER})});

		actor.send({type: 'form.edited'});

		expect(actor.getSnapshot().matches('ConfirmingTakeover')).toBe(true);

		actor.send({type: 'takeover.cancel'});

		expect(reverts).toHaveLength(1);
		expect(actor.getSnapshot().matches({Ready: 'AssignedToOther'})).toBe(true);
		expect(assignments).toEqual([]);
	});

	it('should replace the other assignee when the case worker confirms "Assign to me"', async ({worker}) => {
		const {actor, assignments, reverts} = startCaseTask(worker, {shown: createUserTask({assignee: OTHER_USER})});

		actor.send({type: 'assign'});
		actor.send({type: 'takeover.confirm'});

		await expect.poll(() => assignments).toEqual([{assignee: CURRENT_USER, allowOverride: true}]);
		expect(reverts).toEqual([]);
	});

	it('should claim an unassigned task before completing it, once the page shows the assignment', async ({worker}) => {
		const {actor, assignments, completions, showServerTask} = startCaseTask(worker, {
			shown: createUserTask({assignee: null}),
		});

		actor.send({type: 'task.complete', variables: {approved: true}});

		await expect.poll(() => actor.getSnapshot().matches({EnsuringAssignee: 'Syncing'})).toBe(true);
		expect(assignments).toEqual([{assignee: CURRENT_USER, allowOverride: false}]);
		expect(completions).toEqual([]);

		showServerTask();

		await expect.poll(() => completions).toEqual([{approved: true}]);
	});

	it('should ask before saving when someone else took the task since the page loaded it', async ({worker}) => {
		const {actor, assignments, reverts} = startCaseTask(worker, {
			shown: createUserTask({assignee: CURRENT_USER}),
			onServer: createUserTask({assignee: OTHER_USER}),
		});

		actor.send({type: 'draft.save', variables: {note: 'pending'}});

		await expect.poll(() => actor.getSnapshot().matches('ConfirmingTakeover')).toBe(true);

		actor.send({type: 'takeover.cancel'});

		expect(assignments).toEqual([]);
		expect(reverts).toEqual([]);
	});
});
